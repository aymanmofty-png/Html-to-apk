package com.ghalaba.helper

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainActivity : FragmentActivity() {

    private lateinit var store: Store
    private lateinit var root: FrameLayout
    private lateinit var ui: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var engineJs = ""
    private var userAgent = ""

    // طبقة النماذج
    private var formsLayer: LinearLayout? = null
    private var tabsRow: LinearLayout? = null
    private var webBox: FrameLayout? = null
    private var statusTv: TextView? = null
    private var titleTv: TextView? = null
    private val tabs = mutableListOf<FormTab>()
    private var current = 0
    private var originalUrl = ""

    // طبقة الحسابات
    private var accountsLayer: LinearLayout? = null
    private var accountsWeb: WebView? = null

    // القفل
    private var lockLayer: LinearLayout? = null
    private var unlocked = false
    private var stoppedAt = 0L

    private var pendingUrl: String? = null
    private var uiReady = false

    class FormTab(
        val pid: String,
        val label: String,
        val email: String,
        val profile: JSONObject,
        val web: WebView,
        val chip: TextView,
        val startUrl: String
    ) {
        var state = "loading"
        var report: JSONObject? = null
        var retries = 0
        var loggedState = ""
        var title = ""
    }

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> if (uri != null) doExport(uri) }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) doImport(uri) }

    // ------------------------------------------------------------------ دورة الحياة

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        engineJs = try { assets.open("engine.js").bufferedReader(Charsets.UTF_8).use { it.readText() } } catch (e: Exception) { "" }
        userAgent = try {
            WebSettings.getDefaultUserAgent(this)
                .replace("; wv", "")
                .replace(Regex("Version/\\d+(\\.\\d+)* "), "")
        } catch (e: Exception) { "" }

        CookieManager.getInstance().setAcceptCookie(true)

        root = FrameLayout(this)
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL
        ui = WebView(this)
        ui.settings.javaScriptEnabled = true
        ui.settings.domStorageEnabled = true
        ui.settings.allowFileAccess = true
        ui.settings.textZoom = 100
        ui.addJavascriptInterface(AppBridge(), "App")
        ui.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return !request.url.toString().startsWith("file:")
            }
            override fun onPageFinished(view: WebView, url: String) {
                uiReady = true
                deliverPendingToUi()
            }
        }
        ui.webChromeClient = DialogChrome()
        root.addView(ui, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(root)
        ui.loadUrl("file:///android_asset/ui/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = onBack()
        })

        handleIntent(intent)
        if (lockEnabled()) showLock() else unlocked = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (uiReady) ui.evaluateJavascript("window.onResume&&window.onResume()", null)
    }

    override fun onStart() {
        super.onStart()
        if (stoppedAt > 0 && lockEnabled() && SystemClock.elapsedRealtime() - stoppedAt > 3 * 60_000) {
            unlocked = false
            showLock()
        }
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = SystemClock.elapsedRealtime()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        closeForms(force = true)
        super.onDestroy()
    }

    private fun onBack() {
        when {
            lockLayer != null -> finish()
            accountsLayer != null -> {
                val w = accountsWeb
                if (w != null && w.canGoBack()) w.goBack() else closeAccounts()
            }
            formsLayer != null -> askCloseForms()
            else -> ui.evaluateJavascript(
                "(function(){var s=document.getElementById('sheet');if(s&&s.classList.contains('on')){closeSheet();return 1}return 0})()"
            ) { r -> if (r != "1") finish() }
        }
    }

    // ------------------------------------------------------------------ الروابط المشاركة

    private fun extractUrl(text: String?): String? {
        if (text == null) return null
        val m = Regex("https?://[^\\s\"'<>]+").find(text) ?: return null
        return m.value.trimEnd('.', ',', ')', '،')
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val url = when (intent.action) {
            Intent.ACTION_SEND -> extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT))
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        intent.action = Intent.ACTION_MAIN // حتى لا يُعاد عند تدوير الشاشة
        pendingUrl = url
        if (unlocked) processPending()
    }

    private fun processPending() {
        val url = pendingUrl ?: return
        val d = store.dataJson()
        val st = d.getJSONObject("settings")
        val last = st.optJSONArray("lastSelected") ?: JSONArray()
        if (st.optBoolean("instant", false) && last.length() > 0 && formsLayer == null) {
            pendingUrl = null
            addFormToList(d, url)
            store.writeData(d.toString())
            notifyUiData()
            val ids = mutableListOf<String>()
            for (i in 0 until last.length()) ids.add(last.getString(i))
            startForms(url, ids)
        } else {
            deliverPendingToUi()
        }
    }

    private fun deliverPendingToUi() {
        val url = pendingUrl ?: return
        if (!uiReady || !unlocked) return
        if (formsLayer != null) return
        pendingUrl = null
        ui.evaluateJavascript("window.onSharedUrl&&window.onSharedUrl(${JSONObject.quote(url)})", null)
    }

    private fun addFormToList(d: JSONObject, url: String) {
        val key = formKey(url)
        val forms = d.getJSONArray("forms")
        val out = JSONArray()
        out.put(JSONObject().put("key", key).put("url", url).put("title", "").put("ts", System.currentTimeMillis()))
        for (i in 0 until forms.length()) {
            val f = forms.getJSONObject(i)
            if (f.optString("key") != key && out.length() < 30) out.put(f)
        }
        d.put("forms", out)
    }

    private fun formKey(u: String): String {
        Regex("/forms/d/(?:e/)?([\\w-]{10,})").find(u)?.let { return it.groupValues[1] }
        Regex("forms\\.gle/([\\w-]+)").find(u)?.let { return "gle:" + it.groupValues[1] }
        return u.substringBefore('?')
    }

    // ------------------------------------------------------------------ جسر الواجهة

    inner class AppBridge {
        @JavascriptInterface fun load(): String = store.readData()
        @JavascriptInterface fun save(json: String) { store.writeData(json) }
        @JavascriptInterface fun log(): String = store.readLog()
        @JavascriptInterface fun clearLog() { store.writeLog("[]") }
        @JavascriptInterface fun version(): String = "الإصدار " + try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) { "" }
        @JavascriptInterface fun toast(msg: String) { runOnUiThread { toastMsg(msg) } }
        @JavascriptInterface fun pendingUrl(): String {
            val u = pendingUrl ?: return ""
            if (!unlocked) return ""
            pendingUrl = null
            return u
        }
        @JavascriptInterface fun clipboard(): String {
            var result = ""
            val latch = CountDownLatch(1)
            runOnUiThread {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip
                    if (clip != null && clip.itemCount > 0) {
                        result = clip.getItemAt(0).coerceToText(this@MainActivity)?.toString() ?: ""
                    }
                } catch (_: Exception) {}
                latch.countDown()
            }
            latch.await(1500, TimeUnit.MILLISECONDS)
            return result
        }
        @JavascriptInterface fun openForms(url: String, idsJson: String) {
            val ids = mutableListOf<String>()
            try {
                val a = JSONArray(idsJson)
                for (i in 0 until a.length()) ids.add(a.getString(i))
            } catch (_: Exception) {}
            runOnUiThread { startForms(url, ids) }
        }
        @JavascriptInterface fun addAccount() { runOnUiThread { openAccounts() } }
        @JavascriptInterface fun exportData() {
            runOnUiThread { exportLauncher.launch("musaed-backup.json") }
        }
        @JavascriptInterface fun importData() {
            runOnUiThread { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
        }
        @JavascriptInterface fun setLock(enable: Boolean): String {
            if (!enable) return "ok"
            return if (BiometricManager.from(this@MainActivity).canAuthenticate(authenticators()) ==
                BiometricManager.BIOMETRIC_SUCCESS) "ok" else "unavailable"
        }
    }

    private fun notifyUiData() {
        if (uiReady) ui.evaluateJavascript("window.onDataChanged&&window.onDataChanged()", null)
    }

    // ------------------------------------------------------------------ النماذج

    private fun withAuth(url: String, email: String): String {
        if (email.isBlank()) return url
        return try {
            val u = Uri.parse(url)
            val host = u.host ?: return url
            if (!host.contains("docs.google.com") || !(u.path ?: "").contains("/forms")) return url
            if (u.getQueryParameter("authuser") == email) return url
            val b = u.buildUpon().clearQuery()
            for (name in u.queryParameterNames) {
                if (name == "authuser") continue
                for (v in u.getQueryParameters(name)) b.appendQueryParameter(name, v)
            }
            b.appendQueryParameter("authuser", email)
            b.build().toString()
        } catch (e: Exception) { url }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWeb(): WebView {
        val w = WebView(this)
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.setSupportMultipleWindows(false)
        s.javaScriptCanOpenWindowsAutomatically = false
        if (userAgent.isNotBlank()) s.userAgentString = userAgent
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.webChromeClient = DialogChrome()
        return w
    }

    private fun startForms(url: String, ids: List<String>) {
        if (ids.isEmpty() || url.isBlank()) return
        closeForms(force = true)
        val d = store.dataJson()
        val profiles = d.getJSONArray("profiles")
        val byId = HashMap<String, JSONObject>()
        for (i in 0 until profiles.length()) {
            val p = profiles.getJSONObject(i)
            byId[p.optString("pid")] = p
        }
        originalUrl = url
        buildFormsLayer()
        ids.forEachIndexed { idx, pid ->
            val p = byId[pid] ?: return@forEachIndexed
            val label = p.optString("label").ifBlank { p.optString("name").ifBlank { "بدون اسم" } }
            val email = p.optString("email").trim()
            val web = newWeb()
            val chip = makeChip(label)
            val tab = FormTab(pid, label, email, p, web, chip, withAuth(url, email))
            val index = tabs.size
            tabs.add(tab)
            web.addJavascriptInterface(FormBridge(), "MusaedBridge")
            web.webViewClient = FormClient(index)
            chip.setOnClickListener { select(index) }
            tabsRow?.addView(chip)
            webBox?.addView(web, FrameLayout.LayoutParams(MATCH, MATCH))
            web.visibility = View.INVISIBLE
            web.loadUrl(tab.startUrl)
        }
        if (tabs.isEmpty()) { closeForms(force = true); toastMsg("لم يتم العثور على الأشخاص"); return }
        titleTv?.text = "النماذج المفتوحة (${tabs.size})"
        select(0)
    }

    inner class FormClient(private val index: Int) : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val u = request.url.toString()
            if (!u.startsWith("http")) return true
            if (!request.isForMainFrame) return false
            val tab = tabs.getOrNull(index) ?: return false
            val fixed = withAuth(u, tab.email)
            if (fixed != u && request.method.equals("GET", true)) {
                view.loadUrl(fixed)
                return true
            }
            return false
        }

        override fun onPageFinished(view: WebView, url: String) {
            val tab = tabs.getOrNull(index) ?: return
            if (url.startsWith("about:")) return
            inject(index)
            CookieManager.getInstance().flush()
            if (tab.state == "loading" || tab.state == "closed") updateChip(tab)
        }
    }

    inner class FormBridge {
        @JavascriptInterface fun report(tab: Int, json: String) {
            runOnUiThread { onReport(tab, json) }
        }
    }

    private fun inject(index: Int, force: Boolean = false) {
        val tab = tabs.getOrNull(index) ?: return
        val d = store.dataJson()
        val st = d.getJSONObject("settings")
        val cfg = JSONObject()
            .put("data", tab.profile)
            .put("learned", d.getJSONObject("learned"))
            .put("opts", JSONObject()
                .put("autoSubmit", st.optBoolean("autoSubmit", false))
                .put("autoNext", st.optBoolean("autoNext", true))
                .put("highlight", true)
                .put("force", force))
            .put("tab", index)
        tab.web.evaluateJavascript("window.__MUSAED=$cfg;\n$engineJs", null)
    }

    private fun onReport(index: Int, json: String) {
        val tab = tabs.getOrNull(index) ?: return
        val r = try { JSONObject(json) } catch (e: Exception) { return }
        val state = r.optString("state")
        val t = r.optString("title")
        if (t.isNotBlank() && !t.contains("Google", true)) tab.title = t
        else if (t.isNotBlank() && tab.title.isBlank()) tab.title = t.replace(" - Google Forms", "").replace(" - نماذج Google", "")
        when (state) {
            "form" -> {
                tab.report = r
                tab.state = when {
                    r.optString("action") == "submit" -> "submitting"
                    r.optInt("missingReq") == 0 -> "ready"
                    else -> "missing"
                }
                tab.retries = 0
                saveTitle(tab.title)
            }
            "done" -> { tab.state = "done"; logState(tab, "done") }
            "already" -> { tab.state = "already"; logState(tab, "already") }
            "signin" -> { tab.state = "signin"; logState(tab, "signin") }
            "closed" -> {
                tab.state = "closed"
                val retry = store.dataJson().getJSONObject("settings").optBoolean("retry", true)
                if (retry && tab.retries < 60) {
                    tab.retries++
                    handler.postDelayed({
                        if (tabs.getOrNull(index) === tab && tab.state == "closed") tab.web.loadUrl(tab.startUrl)
                    }, 3000)
                } else logState(tab, "closed")
            }
            else -> {}
        }
        updateChip(tab)
        if (index == current) updateStatus()
    }

    private fun saveTitle(title: String) {
        if (title.isBlank()) return
        val d = store.dataJson()
        val forms = d.getJSONArray("forms")
        val key = formKey(originalUrl)
        var changed = false
        for (i in 0 until forms.length()) {
            val f = forms.getJSONObject(i)
            if (f.optString("key") == key && f.optString("title") != title) {
                f.put("title", title); changed = true
            }
        }
        if (changed) store.writeData(d.toString())
    }

    private fun logState(tab: FormTab, state: String) {
        // نسجّل كل حالة مرة واحدة لكل تبويب، والحالة النهائية تستبدل «فُتح ولم يُرسل»
        if (tab.loggedState == state || tab.loggedState == "done") return
        if (state == "form" && tab.loggedState.isNotEmpty()) return
        tab.loggedState = state
        store.appendLog(
            JSONObject()
                .put("pid", tab.pid)
                .put("label", tab.label)
                .put("formKey", formKey(originalUrl))
                .put("url", originalUrl)
                .put("title", tab.title)
                .put("state", state)
                .put("ts", System.currentTimeMillis())
        )
    }

    // ------------------------------------------------------------------ واجهة النماذج

    private fun buildFormsLayer() {
        val layer = LinearLayout(this)
        layer.orientation = LinearLayout.VERTICAL
        layer.layoutDirection = View.LAYOUT_DIRECTION_RTL
        layer.setBackgroundColor(Color.WHITE)
        layer.isClickable = true

        // الشريط العلوي
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        top.setBackgroundColor(PRI)
        top.setPadding(dp(12), dp(8), dp(12), dp(8))
        val title = TextView(this)
        title.setTextColor(Color.WHITE)
        title.textSize = 17f
        title.setTypeface(title.typeface, Typeface.BOLD)
        titleTv = title
        top.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        top.addView(button("✕ إغلاق", 0x33FFFFFF, Color.WHITE) { askCloseForms() })
        layer.addView(top, LinearLayout.LayoutParams(MATCH, WRAP))

        // تبويبات الأشخاص
        val hs = HorizontalScrollView(this)
        hs.isHorizontalScrollBarEnabled = false
        hs.setBackgroundColor(0xFFF3F6F6.toInt())
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(dp(8), dp(8), dp(8), dp(8))
        tabsRow = row
        hs.addView(row)
        layer.addView(hs, LinearLayout.LayoutParams(MATCH, WRAP))

        // حالة التبويب الحالي
        val status = TextView(this)
        status.textSize = 14f
        status.setPadding(dp(14), dp(8), dp(14), dp(8))
        status.setTextColor(INK)
        status.setBackgroundColor(0xFFE3F4F1.toInt())
        statusTv = status
        layer.addView(status, LinearLayout.LayoutParams(MATCH, WRAP))

        val box = FrameLayout(this)
        webBox = box
        layer.addView(box, LinearLayout.LayoutParams(MATCH, 0, 1f))

        // الأزرار السفلية
        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.HORIZONTAL
        bottom.setPadding(dp(6), dp(6), dp(6), dp(6))
        bottom.setBackgroundColor(Color.WHITE)
        bottom.elevation = dp(8).toFloat()
        bottom.addView(button("🔄 تعبئة", 0xFFE3F4F1.toInt(), PRI) { refill(current) }, weighted())
        bottom.addView(button("❓ غير المعبأة", 0xFFFDF3DC.toInt(), 0xFF7A5200.toInt()) { showMissing() }, weighted())
        bottom.addView(button("📨 إرسال", PRI, Color.WHITE) { submit(current) }, weighted())
        bottom.addView(button("📨 الكل", 0xFF0A4F66.toInt(), Color.WHITE) { submitAll() }, weighted())
        layer.addView(bottom, LinearLayout.LayoutParams(MATCH, WRAP))

        formsLayer = layer
        root.addView(layer, FrameLayout.LayoutParams(MATCH, MATCH))
        lockLayer?.bringToFront()
    }

    private fun weighted(): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(0, WRAP, 1f)
        lp.setMargins(dp(3), 0, dp(3), 0)
        return lp
    }

    private fun button(text: String, bg: Int, fg: Int, onClick: () -> Unit): TextView {
        val b = TextView(this)
        b.text = text
        b.setTextColor(fg)
        b.textSize = 14f
        b.gravity = Gravity.CENTER
        b.setTypeface(b.typeface, Typeface.BOLD)
        b.setPadding(dp(10), dp(11), dp(10), dp(11))
        b.maxLines = 1
        val g = GradientDrawable()
        g.cornerRadius = dp(12).toFloat()
        g.setColor(bg)
        b.background = g
        b.setOnClickListener { onClick() }
        return b
    }

    private fun makeChip(label: String): TextView {
        val c = TextView(this)
        c.text = label
        c.textSize = 14f
        c.setTypeface(c.typeface, Typeface.BOLD)
        c.setPadding(dp(14), dp(8), dp(14), dp(8))
        c.maxLines = 1
        val lp = LinearLayout.LayoutParams(WRAP, WRAP)
        lp.setMargins(dp(4), 0, dp(4), 0)
        c.layoutParams = lp
        return c
    }

    private fun stateInfo(tab: FormTab): Triple<String, Int, Int> {
        // نص، لون الخلفية، لون الخط
        return when (tab.state) {
            "ready" -> Triple("✓ جاهز", 0xFFDCFCE7.toInt(), 0xFF166534.toInt())
            "missing" -> Triple("⚠ ينقص ${tab.report?.optInt("missingReq") ?: 0}", 0xFFFEF3C7.toInt(), 0xFF92400E.toInt())
            "submitting" -> Triple("⏳ يُرسل", 0xFFE0F2FE.toInt(), 0xFF075985.toInt())
            "done" -> Triple("✅ أُرسل", 0xFFDBEAFE.toInt(), 0xFF1E40AF.toInt())
            "already" -> Triple("↩ سجّل سابقًا", 0xFFF3E8FF.toInt(), 0xFF6B21A8.toInt())
            "signin" -> Triple("🔑 يحتاج دخول", 0xFFFDECEC.toInt(), 0xFFB91C1C.toInt())
            "closed" -> Triple(if (tab.retries > 0) "⛔ مغلق ↻${tab.retries}" else "⛔ مغلق", 0xFFFDECEC.toInt(), 0xFFB91C1C.toInt())
            else -> Triple("⏳", 0xFFEEF2F2.toInt(), 0xFF475569.toInt())
        }
    }

    private fun updateChip(tab: FormTab) {
        val (txt, bg, fg) = stateInfo(tab)
        tab.chip.text = "${tab.label}  $txt"
        tab.chip.setTextColor(fg)
        val g = GradientDrawable()
        g.cornerRadius = dp(20).toFloat()
        g.setColor(bg)
        val sel = tabs.indexOf(tab) == current
        g.setStroke(if (sel) dp(3) else dp(1), if (sel) PRI else 0x22000000)
        tab.chip.background = g
    }

    private fun select(i: Int) {
        if (i !in tabs.indices) return
        current = i
        tabs.forEachIndexed { idx, t ->
            t.web.visibility = if (idx == i) View.VISIBLE else View.INVISIBLE
            updateChip(t)
        }
        tabs[i].web.bringToFront()
        updateStatus()
    }

    private fun updateStatus() {
        val tab = tabs.getOrNull(current) ?: return
        val r = tab.report
        val msg = when (tab.state) {
            "loading" -> "${tab.label}: جارٍ فتح النموذج…" + if (tab.email.isNotBlank()) " (${tab.email})" else ""
            "ready" -> "${tab.label}: عُبّئ ${r?.optInt("filled")} من ${r?.optInt("total")} — كل المطلوب جاهز، راجع واضغط «إرسال»"
            "missing" -> "${tab.label}: ينقص ${r?.optInt("missingReq")} سؤال مطلوب (بالأحمر). اضغط «غير المعبأة» لتعليم التطبيق"
            "submitting" -> "${tab.label}: جارٍ الإرسال…"
            "done" -> "${tab.label}: ✅ تم الإرسال بنجاح"
            "already" -> "${tab.label}: هذا الحساب أرسل ردًا من قبل على هذا النموذج"
            "signin" -> "${tab.label}: النموذج يطلب تسجيل الدخول. أضف حساب ${tab.email.ifBlank { "جوجل" }} من الإعدادات ← حسابات جوجل"
            "closed" -> "${tab.label}: النموذج مغلق حاليًا" + if (tab.retries > 0) " — إعادة المحاولة كل 3 ثوانٍ (${tab.retries})" else ""
            else -> tab.label
        }
        statusTv?.text = msg
    }

    private fun refill(i: Int) {
        val tab = tabs.getOrNull(i) ?: return
        if (tab.state == "closed" || tab.state == "signin" || tab.state == "loading") {
            tab.state = "loading"; tab.retries = 0
            tab.web.loadUrl(tab.startUrl)
            updateChip(tab); updateStatus()
        } else inject(i, true)
    }

    private fun submit(i: Int) {
        val tab = tabs.getOrNull(i) ?: return
        tab.web.evaluateJavascript("window.__musaedSubmit?window.__musaedSubmit():'none'") { r ->
            when (r) {
                "\"ok\"" -> { tab.state = "submitting"; updateChip(tab); updateStatus() }
                "\"next\"" -> toastMsg("انتقل للصفحة التالية")
                else -> toastMsg("لم أجد زر الإرسال في هذه الصفحة")
            }
        }
    }

    private fun submitAll() {
        val ready = tabs.filter { it.state == "ready" }
        val notReady = tabs.filter { it.state != "ready" && it.state != "done" && it.state != "already" }
        if (ready.isEmpty()) { toastMsg("لا يوجد نموذج جاهز للإرسال"); return }
        var msg = "سيتم إرسال نماذج:\n" + ready.joinToString("، ") { it.label }
        if (notReady.isNotEmpty()) msg += "\n\nلن تُرسل (غير مكتملة): " + notReady.joinToString("، ") { it.label }
        dialog().setTitle("إرسال الكل").setMessage(msg)
            .setPositiveButton("إرسال") { _, _ -> ready.forEach { submit(tabs.indexOf(it)) } }
            .setNegativeButton("إلغاء", null)
            .showRtl()
    }

    private fun askCloseForms() {
        val open = tabs.count { it.state != "done" && it.state != "already" }
        if (open == 0) { closeForms(force = false); return }
        dialog().setTitle("إغلاق النماذج؟")
            .setMessage("يوجد $open نموذج لم يُرسل بعد. هل تريد الإغلاق؟")
            .setPositiveButton("إغلاق") { _, _ -> closeForms(force = false) }
            .setNegativeButton("رجوع", null)
            .showRtl()
    }

    private fun closeForms(force: Boolean) {
        handler.removeCallbacksAndMessages(null)
        tabs.forEach {
            try {
                it.web.stopLoading()
                (it.web.parent as? ViewGroup)?.removeView(it.web)
                it.web.destroy()
            } catch (_: Exception) {}
        }
        tabs.clear()
        formsLayer?.let { root.removeView(it) }
        formsLayer = null; tabsRow = null; webBox = null; statusTv = null; titleTv = null
        current = 0
        CookieManager.getInstance().flush()
        if (!force) {
            notifyUiData()
            deliverPendingToUi()
        }
    }

    // ------------------------------------------------------------------ تعليم الأسئلة

    private val fieldNames = listOf(
        "name" to "الاسم الرباعي", "id" to "رقم الهوية", "phone" to "رقم الجوال", "altPhone" to "رقم بديل",
        "email" to "الإيميل", "birth" to "تاريخ الميلاد", "marital" to "الحالة الاجتماعية",
        "husbandName" to "اسم الزوج", "husbandId" to "هوية الزوج", "wifeName" to "اسم الزوجة",
        "wifeId" to "هوية الزوجة", "spouseBirth" to "ميلاد الزوج/ة", "familyCount" to "عدد الأفراد",
        "residence" to "مكان السكن", "received" to "هل سبق الاستلام", "clothingSize" to "المقاس"
    )

    private fun showMissing() {
        val tab = tabs.getOrNull(current) ?: return
        val r = tab.report
        if (r == null) { toastMsg("انتظر حتى يُفتح النموذج"); return }
        val items = r.optJSONArray("items") ?: JSONArray()
        val list = mutableListOf<JSONObject>()
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            if (it.optString("st") != "filled") list.add(it)
        }
        if (list.isEmpty()) { toastMsg("كل الأسئلة معبأة ✓"); return }
        val labels = list.map { item ->
            val why = when (item.optString("st")) {
                "unknown" -> "لم أفهم السؤال"
                "nodata" -> "لا توجد قيمة لهذا الشخص"
                "skip" -> "متجاهَل"
                else -> "لم تنجح التعبئة"
            }
            (if (item.optBoolean("req")) "🔴 " else "🟡 ") + item.optString("h") + "\n   ($why)"
        }.toTypedArray()
        dialog().setTitle("اختر سؤالًا لتعليمه للتطبيق")
            .setItems(labels) { _, which -> chooseField(list[which]) }
            .setNegativeButton("إغلاق", null)
            .showRtl()
    }

    private fun chooseField(item: JSONObject) {
        val tab = tabs.getOrNull(current) ?: return
        val keys = mutableListOf<String>()
        val names = mutableListOf<String>()
        names.add("✍️ إجابة خاصة لـ ${tab.label}…"); keys.add("__value")
        fieldNames.forEach { (k, n) -> keys.add(k); names.add(n) }
        // الحقول الإضافية الموجودة عند كل الأشخاص
        val seen = HashSet<String>()
        val profiles = store.dataJson().getJSONArray("profiles")
        for (i in 0 until profiles.length()) {
            val cs = profiles.getJSONObject(i).optJSONArray("custom") ?: continue
            for (j in 0 until cs.length()) {
                val l = cs.getJSONObject(j).optString("label")
                if (l.isNotBlank() && seen.add(l)) { keys.add("custom:$l"); names.add("➕ $l") }
            }
        }
        names.add("🚫 تجاهل هذا السؤال دائمًا"); keys.add("skip")
        dialog().setTitle(item.optString("h"))
            .setItems(names.toTypedArray()) { _, which ->
                val k = keys[which]
                if (k == "__value") askCustomValue(item) else learn(item.optString("k"), k)
            }
            .setNegativeButton("إلغاء", null)
            .showRtl()
    }

    private fun learn(key: String, field: String) {
        if (key.isBlank()) return
        val d = store.dataJson()
        d.getJSONObject("learned").put(key, field)
        store.writeData(d.toString())
        toastMsg("تعلّمتُ هذا السؤال ✓")
        tabs.indices.forEach { refillIfOpen(it) }
    }

    private fun refillIfOpen(i: Int) {
        val t = tabs.getOrNull(i) ?: return
        if (t.state == "ready" || t.state == "missing") inject(i, true)
    }

    private fun askCustomValue(item: JSONObject) {
        val tab = tabs.getOrNull(current) ?: return
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT
        input.hint = "الإجابة"
        input.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val box = FrameLayout(this)
        box.setPadding(dp(20), dp(8), dp(20), 0)
        box.addView(input)
        dialog().setTitle(item.optString("h"))
            .setMessage("اكتب إجابة ${tab.label} لهذا السؤال، وسأحفظها في بياناته")
            .setView(box)
            .setPositiveButton("حفظ") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isEmpty()) return@setPositiveButton
                val label = item.optString("h").trim()
                val d = store.dataJson()
                val profiles = d.getJSONArray("profiles")
                for (i in 0 until profiles.length()) {
                    val p = profiles.getJSONObject(i)
                    if (p.optString("pid") != tab.pid) continue
                    val cs = p.optJSONArray("custom") ?: JSONArray()
                    var found = false
                    for (j in 0 until cs.length()) {
                        val c = cs.getJSONObject(j)
                        if (c.optString("label") == label) { c.put("value", v); found = true }
                    }
                    if (!found) cs.put(JSONObject().put("label", label).put("value", v))
                    p.put("custom", cs)
                    // نحدّث نسخة التبويب أيضًا
                    tab.profile.put("custom", JSONArray(cs.toString()))
                }
                d.getJSONObject("learned").put(item.optString("k"), "custom:$label")
                store.writeData(d.toString())
                toastMsg("تم الحفظ ✓")
                inject(current, true)
            }
            .setNegativeButton("إلغاء", null)
            .showRtl()
    }

    // ------------------------------------------------------------------ حسابات جوجل

    private fun openAccounts() {
        if (accountsLayer != null) return
        val layer = LinearLayout(this)
        layer.orientation = LinearLayout.VERTICAL
        layer.layoutDirection = View.LAYOUT_DIRECTION_RTL
        layer.setBackgroundColor(Color.WHITE)
        layer.isClickable = true
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        top.setBackgroundColor(PRI)
        top.setPadding(dp(12), dp(8), dp(12), dp(8))
        val t = TextView(this)
        t.text = "حسابات جوجل"
        t.textSize = 17f
        t.setTextColor(Color.WHITE)
        t.setTypeface(t.typeface, Typeface.BOLD)
        top.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
        val add = button("＋ حساب آخر", 0x33FFFFFF, Color.WHITE) { accountsWeb?.loadUrl(ADD_ACCOUNT_URL) }
        top.addView(add)
        val sp = View(this); top.addView(sp, LinearLayout.LayoutParams(dp(8), 1))
        top.addView(button("تم ✓", Color.WHITE, PRI) { closeAccounts() })
        layer.addView(top, LinearLayout.LayoutParams(MATCH, WRAP))
        val hint = TextView(this)
        hint.text = "سجّل الدخول بإيميل كل شخص. بعد كل حساب اضغط «＋ حساب آخر». الحسابات تبقى محفوظة داخل التطبيق (حتى 10 حسابات)."
        hint.textSize = 13.5f
        hint.setTextColor(INK)
        hint.setBackgroundColor(0xFFFDF3DC.toInt())
        hint.setPadding(dp(14), dp(8), dp(14), dp(8))
        layer.addView(hint, LinearLayout.LayoutParams(MATCH, WRAP))
        val w = newWeb()
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return !request.url.toString().startsWith("http")
            }
            override fun onPageFinished(view: WebView, url: String) { CookieManager.getInstance().flush() }
        }
        layer.addView(w, LinearLayout.LayoutParams(MATCH, 0, 1f))
        accountsWeb = w
        accountsLayer = layer
        root.addView(layer, FrameLayout.LayoutParams(MATCH, MATCH))
        lockLayer?.bringToFront()
        w.loadUrl(ADD_ACCOUNT_URL)
    }

    private fun closeAccounts() {
        CookieManager.getInstance().flush()
        accountsWeb?.let { try { it.stopLoading(); (it.parent as? ViewGroup)?.removeView(it); it.destroy() } catch (_: Exception) {} }
        accountsWeb = null
        accountsLayer?.let { root.removeView(it) }
        accountsLayer = null
    }

    // ------------------------------------------------------------------ التصدير والاستيراد

    private fun doExport(uri: Uri) {
        try {
            val out = JSONObject()
                .put("app", "musaed-alghalaba")
                .put("v", 1)
                .put("data", store.dataJson())
                .put("log", JSONArray(store.readLog()))
            contentResolver.openOutputStream(uri)?.use { it.write(out.toString(2).toByteArray(Charsets.UTF_8)) }
            toastMsg("تم حفظ النسخة الاحتياطية ✓")
        } catch (e: Exception) {
            toastMsg("تعذّر الحفظ: ${e.message}")
        }
    }

    private fun doImport(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: return
            val o = JSONObject(text)
            val data = if (o.has("data")) o.getJSONObject("data") else o
            if (!data.has("profiles")) { toastMsg("هذا الملف ليس نسخة من مساعد الغلابا"); return }
            val n = data.getJSONArray("profiles").length()
            dialog().setTitle("استيراد النسخة")
                .setMessage("الملف يحتوي $n شخص. سيستبدل البيانات الحالية. متابعة؟")
                .setPositiveButton("استيراد") { _, _ ->
                    store.writeData(data.toString())
                    if (o.has("log")) store.writeLog(o.getJSONArray("log").toString())
                    ui.evaluateJavascript("window.onImported&&window.onImported()", null)
                }
                .setNegativeButton("إلغاء", null)
                .showRtl()
        } catch (e: Exception) {
            toastMsg("الملف غير صالح")
        }
    }

    // ------------------------------------------------------------------ القفل بالبصمة

    private fun lockEnabled(): Boolean = try {
        store.dataJson().getJSONObject("settings").optBoolean("lock", false)
    } catch (e: Exception) { false }

    private fun authenticators(): Int =
        if (Build.VERSION.SDK_INT >= 30)
            BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        else BiometricManager.Authenticators.BIOMETRIC_WEAK

    private fun showLock() {
        if (lockLayer == null) {
            val l = LinearLayout(this)
            l.orientation = LinearLayout.VERTICAL
            l.gravity = Gravity.CENTER
            l.isClickable = true
            l.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF14A38B.toInt(), 0xFF0A4F66.toInt())
            )
            val icon = android.widget.ImageView(this)
            icon.setImageDrawable(ContextCompat.getDrawable(this, R.mipmap.ic_launcher))
            l.addView(icon, LinearLayout.LayoutParams(dp(96), dp(96)))
            val t = TextView(this)
            t.text = "مساعد الغلابا مقفل"
            t.textSize = 20f
            t.setTextColor(Color.WHITE)
            t.gravity = Gravity.CENTER
            t.setPadding(0, dp(16), 0, dp(20))
            l.addView(t)
            l.addView(button("🔓 فتح بالبصمة", Color.WHITE, PRI) { authenticate() })
            lockLayer = l
            root.addView(l, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        lockLayer?.bringToFront()
        handler.postDelayed({ authenticate() }, 300)
    }

    private fun authenticate() {
        if (BiometricManager.from(this).canAuthenticate(authenticators()) != BiometricManager.BIOMETRIC_SUCCESS) {
            // البصمة غير متاحة (حُذفت مثلًا): لا نحبس المستخدم خارج بياناته
            unlock(); return
        }
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { unlock() }
            })
        val b = BiometricPrompt.PromptInfo.Builder()
            .setTitle("مساعد الغلابا")
            .setSubtitle("أكّد هويتك لفتح البيانات")
            .setAllowedAuthenticators(authenticators())
        if (Build.VERSION.SDK_INT < 30) b.setNegativeButtonText("إلغاء")
        try { prompt.authenticate(b.build()) } catch (e: Exception) { unlock() }
    }

    private fun unlock() {
        unlocked = true
        lockLayer?.let { root.removeView(it) }
        lockLayer = null
        processPending()
    }

    // ------------------------------------------------------------------ أدوات

    inner class DialogChrome : WebChromeClient() {
        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
            dialog().setMessage(message).setPositiveButton("حسنًا") { _, _ -> result.confirm() }
                .setOnCancelListener { result.cancel() }.showRtl()
            return true
        }
        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean {
            dialog().setMessage(message)
                .setPositiveButton("نعم") { _, _ -> result.confirm() }
                .setNegativeButton("لا") { _, _ -> result.cancel() }
                .setOnCancelListener { result.cancel() }.showRtl()
            return true
        }
    }

    private fun dialog(): AlertDialog.Builder =
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)

    private fun AlertDialog.Builder.showRtl() {
        val d = create()
        d.show()
        d.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    private fun toastMsg(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private val PRI = 0xFF0F8C7A.toInt()
        private val INK = 0xFF14302F.toInt()
        private const val ADD_ACCOUNT_URL =
            "https://accounts.google.com/AddSession?hl=ar&continue=https%3A%2F%2Fmyaccount.google.com%2F%3Fhl%3Dar"
    }
}
