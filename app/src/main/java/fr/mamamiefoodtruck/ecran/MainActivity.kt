package fr.mamamiefoodtruck.ecran

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var web: WebView
    private var pending: String? = null
    private var awaitingActivation = false
    private val handler = Handler(Looper.getMainLooper())

    // Le lecteur de carte Bluetooth (Mini Card Reader) se deconnecte de Viva Terminal
    // apres un moment d'inactivite. Avant une vente, si ca fait trop longtemps qu'on
    // n'a pas parle a Viva Terminal, on lui envoie d'abord un petit "ping" (comme si
    // on rouvrait l'appli) pour qu'il ait le temps de se reconnecter en Bluetooth,
    // avant d'envoyer la vraie demande de paiement.
    private var lastVivaContactAt: Long = 0L
    private var pingInFlight = false
    private val RECONNECT_GAP_MS = 5 * 60 * 1000L
    private val RECONNECT_DELAY_MS = 4000L
    private var pendingCents: Int = 0
    private var pendingTxId: String? = null

    // Reveil automatique de Viva Terminal a la sortie de veille : quand la tablette
    // revient au premier plan apres une longue pause (ecran eteint), on ouvre Viva
    // Terminal quelques secondes, exactement comme quand on le rouvre a la main,
    // pour qu'il reconnecte le Mini Card Reader. Puis on revient tout seul sur l'ecran client.
    private var pausedAt: Long = 0L
    private var waking = false
    private var wakeStartedAt: Long = 0L
    private var lastPayAt: Long = 0L
    private val WAKE_AFTER_PAUSE_MS = 3 * 60 * 1000L
    private val WAKE_STAY_MS = 12000L

    // Si Viva repond APPLICATION_NOT_LOGGED (5023) a une vente, on fait comme a la main :
    // on ouvre Viva Terminal le temps que le lecteur se resynchronise, puis on relance
    // automatiquement la meme vente (une seule fois par vente).
    private var lastSaleCents: Int = 0
    private var lastSaleId: String? = null
    private val retriedIds = HashSet<String>()
    private val RECOVER_STAY_MS = 12000L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web = WebView(this)
        setContentView(web)
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.cacheMode = WebSettings.LOAD_NO_CACHE
        s.mediaPlaybackRequiresUserGesture = false
        web.addJavascriptInterface(Bridge(), "Android")
        web.setOnLongClickListener { menu(); true }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.toString()
                if (u.startsWith("intent:")) {
                    try {
                        startActivity(Intent.parseUri(u, Intent.URI_INTENT_SCHEME))
                    } catch (e: Exception) {
                    }
                    return true
                }
                if (u.startsWith("mmfecran:")) {
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView, url: String) {
                val p = pending
                if (p != null && url.startsWith("http")) {
                    pending = null
                    deliver(p)
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    view.loadData("<html><body style='font-family:sans-serif;text-align:center;padding-top:30vh'><h2>Connexion en cours...</h2></body></html>", "text/html", "utf-8")
                    handler.postDelayed({ load() }, 5000)
                }
            }

            // Si le processus de rendu de la WebView plante (manque de memoire, etc.),
            // Android ferme toute l'appli par defaut. On recree l'ecran a la place,
            // pour que l'ecran client ne se ferme plus tout seul.
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                try {
                    web.destroy()
                } catch (e: Exception) {
                }
                handler.post { recreate() }
                return true
            }
        }
        handleIntent(intent)
        load()
        // Demarrage a froid de l'appli : on reveille aussi Viva Terminal.
        handler.postDelayed({ wakeViva() }, 3000)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
        val p = pending
        val cur = web.url
        if (p != null && cur != null && cur.startsWith("http")) {
            pending = null
            deliver(p)
        }
    }

    private var overlay: View? = null
    private var asked = false

override fun onPause() {
    super.onPause()
    // L'ecran a pu s'eteindre (mise en veille) ou l'appli passer en arriere-plan :
    // le lien Bluetooth entre Viva Terminal et le Mini Card Reader peut avoir ete
    // coupe entre-temps, meme si ca fait moins de 5 minutes. On force un ping de
    // reconnexion avant le prochain paiement des qu'on revient au premier plan.
    lastVivaContactAt = 0L
    if (!waking) pausedAt = System.currentTimeMillis()
}
    
    override fun onResume() {
        super.onResume()
        val p = pausedAt
        pausedAt = 0L
        if (p > 0L && !waking && pendingTxId == null && !pingInFlight &&
            System.currentTimeMillis() - p > WAKE_AFTER_PAUSE_MS) {
            handler.postDelayed({ wakeViva() }, 800)
        }
        if (Settings.canDrawOverlays(this)) {
            ensureOverlay()
        } else {
            askOverlay()
        }
    }

    private fun askOverlay() {
        if (asked) return
        asked = true
        AlertDialog.Builder(this)
        .setTitle("Autorisation")
        .setMessage("Pour pouvoir annuler un paiement depuis la caisse, autorise Ecran client a s'afficher par-dessus les autres applications.")
        .setPositiveButton("Autoriser") { _, _ ->
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName)))
        }
        .setNegativeButton("Plus tard", null)
        .show()
    }

    private fun ensureOverlay() {
        if (overlay != null) return
        val v = View(applicationContext)
        val lp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
            )
        lp.gravity = Gravity.TOP or Gravity.START
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(v, lp)
            overlay = v
        } catch (e: Exception) {
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                                                   or View.SYSTEM_UI_FLAG_FULLSCREEN
                                                   or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                                   or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                                   or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                                   or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    private fun handleIntent(i: Intent?) {
        val d = i?.data ?: return
        if (d.scheme != "mmfecran") return
        val o = JSONObject()
        for (k in d.queryParameterNames) {
            o.put(k, d.getQueryParameter(k) ?: "")
        }
        i.setData(null)
        if (awaitingActivation) {
            awaitingActivation = false
            showActivationResult(o)
            return
        }
        // Reponse a notre propre ping de reconnexion : on l'avale, elle ne doit pas
        // etre transmise a la page web comme un vrai "abort" du client.
        if (pingInFlight && o.optString("action", "").equals("abort", ignoreCase = true)) {
            pingInFlight = false
            firePendingSale()
            return
        }
        if (tryRecoverNotLogged(o)) return
        reportResultDirect(o)
        pending = o.toString()
    }

    // Rapporte le resultat du paiement directement au serveur (sans dependre de la WebView / JS),
    // en plus de la livraison normale via mmfPayResult. Filet de securite si la page est bloquee,
    // en cours de rechargement, ou si l'appli a ete relancee a froid au moment du callback Viva.
    private fun reportResultDirect(o: JSONObject) {
        if (o.optString("action", "").equals("abort", ignoreCase = true)) return
        Thread {
            try {
                val cfgUrl = getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("url", null) ?: return@Thread
                val m = Regex("(https://[^/]+)/\\?mmf_ecran=([0-9A-Za-z]+)").find(cfgUrl) ?: return@Thread
                val host = m.groupValues[1]
                val tok = m.groupValues[2]
                val sb = StringBuilder()
                fun add(k: String, v: String) {
                    if (sb.isNotEmpty()) sb.append('&')
                    sb.append(java.net.URLEncoder.encode(k, "UTF-8")).append('=').append(java.net.URLEncoder.encode(v, "UTF-8"))
                }
                add("action", "mmf_ecl_result")
                add("k", tok)
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "action" || k == "k") continue
                    add(k, o.optString(k, ""))
                }
                add("id", o.optString("clientTransactionId", ""))
                val body = sb.toString()
                val url = java.net.URL(host + "/wp-admin/admin-ajax.php")
                for (attempt in 0 until 6) {
                    try {
                        val conn = url.openConnection() as java.net.HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.doOutput = true
                        conn.connectTimeout = 8000
                        conn.readTimeout = 8000
                        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                        conn.outputStream.use { it.write(body.toByteArray()) }
                        conn.inputStream.use { it.readBytes() }
                        conn.disconnect()
                        break
                    } catch (e: Exception) {
                        if (attempt < 5) Thread.sleep(2500)
                    }
                }
            } catch (e: Exception) {
            }
        }.start()
    }

    private fun deliver(j: String) {
        ticking = false
        web.evaluateJavascript("window.mmfPayResult && window.mmfPayResult(" + JSONObject.quote(j) + ")", null)
    }

    private fun load() {
        val u = getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("url", null)
        if (u == null) {
            ask()
        } else {
            web.loadUrl(u)
        }
    }

    private fun ask() {
        val et = EditText(this)
        et.hint = "Lien ou code de l'ecran client"
        et.inputType = InputType.TYPE_TEXT_VARIATION_URI
        AlertDialog.Builder(this)
        .setTitle("Ecran client")
        .setMessage("Colle ici le lien de l'ecran client.")
        .setView(et)
        .setCancelable(false)
        .setPositiveButton("OK") { _, _ ->
            val v = et.text.toString().trim()
            var host = "https://mamamiefoodtruck.com"
            var tok: String? = null
            val m = Regex("(https://[^/ ]+)/[?]mmf_ecran=([0-9A-Za-z]+)").find(v)
            if (m != null) {
                host = m.groupValues[1]
                tok = m.groupValues[2]
            } else if (Regex("[0-9A-Za-z]{16,}").matches(v)) {
                tok = v
            }
            if (tok == null) {
                ask()
            } else {
                val url = host + "/?mmf_ecran=" + tok + "&app=1"
                getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putString("url", url).apply()
                web.loadUrl(url)
            }
        }
        .show()
    }

    private fun menu() {
        AlertDialog.Builder(this)
        .setItems(arrayOf("Recharger", "Changer le lien", "Activer la caisse (Viva)", "Reinitialiser Viva (POS)", "Quitter")) { _, w ->
            when (w) {
                0 -> web.reload()
                1 -> ask()
                2 -> askActivation()
                3 -> resetPos()
                else -> finishAffinity()
            }
        }
        .show()
    }

    private var ticking = false
    private val ticker = object : Runnable {
        override fun run() {
            if (!ticking) return
            web.evaluateJavascript("window.mmfPollNow && window.mmfPollNow()", null)
            handler.postDelayed(this, 1500)
        }
    }

    private fun startTicker() {
        if (!ticking) {
            ticking = true
            handler.postDelayed(ticker, 1500)
        }
    }

    private fun abortPay() {
        val uri = "vivapayclient://pay/v1?appId=fr.mamamiefoodtruck.caisse&action=abort&callback=" + Uri.encode("mmfecran://result")
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            startActivity(i)
        } catch (e: ActivityNotFoundException) {
        }
    }

    // Ping silencieux pour reveiller/reconnecter Viva Terminal (et son lien Bluetooth
    // avec le Mini Card Reader) sans faire de vraie vente. Utilise le meme chemin
    // (ouverture de l'appli Viva Terminal) que quand on la rouvre a la main.
    private fun reconnectPing() {
        pingInFlight = true
        val uri = "vivapayclient://pay/v1?appId=fr.mamamiefoodtruck.caisse&action=abort&callback=" + Uri.encode("mmfecran://result")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
        } catch (e: ActivityNotFoundException) {
            pingInFlight = false
            firePendingSale()
        }
    }

    // Ouvre Viva Terminal (comme a la main) puis revient sur l'ecran client.
    private fun wakeViva() {
        if (waking || pendingTxId != null || pingInFlight) return
        val li = packageManager.getLaunchIntentForPackage("com.vivawallet.spoc.payapp") ?: return
        waking = true
        wakeStartedAt = System.currentTimeMillis()
        try {
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(li)
        } catch (e: Exception) {
            waking = false
            return
        }
        handler.postDelayed({
            // Si un paiement a ete lance pendant le reveil, on ne revient pas : on laisse Viva encaisser.
            if (lastPayAt < wakeStartedAt) try {
                val back = Intent(this, MainActivity::class.java)
                back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                startActivity(back)
            } catch (e: Exception) {
            }
            handler.postDelayed({ waking = false }, 1500)
            // Viva vient d'etre reveille : pas besoin d'un 2e ping au prochain paiement.
            lastVivaContactAt = System.currentTimeMillis()
        }, WAKE_STAY_MS)
    }

    private fun tryRecoverNotLogged(o: JSONObject): Boolean {
        val raw = o.toString()
        if (!(raw.contains("NOT_LOGGED", ignoreCase = true) || raw.contains("5023"))) return false
        val id = o.optString("clientTransactionId", "").ifEmpty { lastSaleId ?: "" }
        if (id.isEmpty() || retriedIds.contains(id)) return false
        val cents = if (id == lastSaleId) lastSaleCents else 0
        if (cents <= 0) return false
        retriedIds.add(id)
        val li = packageManager.getLaunchIntentForPackage("com.vivawallet.spoc.payapp") ?: return false
        waking = true
        wakeStartedAt = System.currentTimeMillis()
        lastPayAt = wakeStartedAt
        try {
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(li)
        } catch (e: Exception) {
            waking = false
            return false
        }
        handler.postDelayed({
            lastVivaContactAt = System.currentTimeMillis()
            doLaunchPay(cents, id)
            handler.postDelayed({ waking = false }, 3000)
        }, RECOVER_STAY_MS)
        return true
    }

    private fun firePendingSale() {
        val id = pendingTxId ?: return
        pendingTxId = null
        doLaunchPay(pendingCents, id)
    }

    private fun launchPay(cents: Int, id: String) {
        startTicker()
        val now = System.currentTimeMillis()
        lastPayAt = now
        if (waking) {
            // Viva Terminal est deja ouvert et en train de se reconnecter : on lance la vente directement.
            lastVivaContactAt = now
            doLaunchPay(cents, id)
            return
        }
        val stale = lastVivaContactAt == 0L || (now - lastVivaContactAt) > RECONNECT_GAP_MS
        lastVivaContactAt = now
        if (stale) {
            pendingCents = cents
            pendingTxId = id
            handler.postDelayed({ firePendingSale() }, RECONNECT_DELAY_MS)
            reconnectPing()
        } else {
            doLaunchPay(cents, id)
        }
    }
    
        private fun doLaunchPay(cents: Int, id: String) {
        lastSaleCents = cents
        lastSaleId = id
        val uri = "vivapayclient://pay/v1?appId=fr.mamamiefoodtruck.caisse&action=sale&amount=" + cents +
        "&clientTransactionId=" + Uri.encode(id) +
        "&customerTrns=" + Uri.encode("Ma Mamie") +
        "&protocol=int_default&paymentMethod=CardPresent&show_transaction_result=false&callback=" + Uri.encode("mmfecran://result")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
        } catch (e: ActivityNotFoundException) {
            val o = JSONObject()
            o.put("status", "fail")
            o.put("message", "Viva Terminal introuvable")
            o.put("clientTransactionId", id)
            deliver(o.toString())
        }
    }

    private fun askActivation() {
        val etKey = EditText(this)
        etKey.hint = "Api Key (portail Viva)"
        AlertDialog.Builder(this)
        .setTitle("Activer la caisse")
        .setMessage("Colle ta cle API Viva (apikey), celle du compte MARCHAND, pas celle du partenaire.")
        .setView(etKey)
        .setNegativeButton("Annuler", null)
        .setPositiveButton("Suivant") { _, _ ->
            val apikey = etKey.text.toString().trim()
            if (apikey.isNotEmpty()) askActivationSecret(apikey)
        }
        .show()
    }

    private fun askActivationSecret(apikey: String) {
        val etSecret = EditText(this)
        etSecret.hint = "Api Secret (portail Viva)"
        AlertDialog.Builder(this)
        .setTitle("Activer la caisse")
        .setMessage("Colle ton secret API Viva (apiSecret).")
        .setView(etSecret)
        .setNegativeButton("Annuler", null)
        .setPositiveButton("Activer") { _, _ ->
            val secret = etSecret.text.toString().trim()
            if (secret.isNotEmpty()) activatePos(apikey, secret)
        }
        .show()
    }

    private fun activatePos(apikey: String, apiSecret: String) {
        awaitingActivation = true
        val uri = "vivapayclient://pay/v1?appId=fr.mamamiefoodtruck.caisse&action=activatePos" +
        "&apikey=" + Uri.encode(apikey) +
        "&apiSecret=" + Uri.encode(apiSecret) +
        "&callback=" + Uri.encode("mmfecran://result")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
        } catch (e: ActivityNotFoundException) {
            awaitingActivation = false
            AlertDialog.Builder(this)
            .setTitle("Erreur")
            .setMessage("Viva Terminal introuvable sur cet appareil.")
            .setPositiveButton("OK", null)
            .show()
        }
    }

    private fun resetPos() {
        awaitingActivation = true
        val uri = "vivapayclient://pay/v1?appId=fr.mamamiefoodtruck.caisse&action=reset&softReset=false" +
        "&callback=" + Uri.encode("mmfecran://result")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
        } catch (e: ActivityNotFoundException) {
            awaitingActivation = false
            AlertDialog.Builder(this)
            .setTitle("Erreur")
            .setMessage("Viva Terminal introuvable sur cet appareil.")
            .setPositiveButton("OK", null)
            .show()
        }
    }

    private fun showActivationResult(o: JSONObject) {
        val status = if (o.has("status")) o.getString("status") else "inconnu"
        val msg = if (status == "success") {
            "Caisse activee avec succes sur cet appareil.\n" + o.toString()
        } else {
            "Echec de l'activation.\n" + o.toString()
        }
        AlertDialog.Builder(this)
        .setTitle("Resultat Viva (" + (if (o.has("action")) o.getString("action") else "?") + ")")
        .setMessage(msg)
        .setPositiveButton("OK", null)
        .show()
    }

    inner class Bridge {
        @JavascriptInterface
        fun pay(cents: Int, id: String) {
            runOnUiThread { launchPay(cents, id) }
        }

        @JavascriptInterface
        fun abort() {
            runOnUiThread { abortPay() }
        }
    }
}
