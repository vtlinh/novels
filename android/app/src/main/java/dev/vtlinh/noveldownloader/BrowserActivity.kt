package dev.vtlinh.noveldownloader

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/* In-app site browser. Native WebView loads the novel sites directly — no
   proxy or CORS to work around — and a sticky header keeps a Download button
   on top. Download normalizes whatever page is open (novel, chapter, or
   listing) to its novel URL and starts the download in place; console
   progress shows in the swipe-away footer. */
class BrowserActivity : AppCompatActivity() {

    companion object {
        /* A page to open instead of the start screen — the novel page's
           website chip. */
        const val EXTRA_URL = "url"

        /* well-known ad/tracking networks; requests to them are answered with
           an empty body so the ad never loads */
        private val AD_HOSTS = listOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "googletagmanager.com", "googletagservices.com", "google-analytics.com",
            "adnxs.com", "adsterra", "hilltopads", "propellerads", "popads.net",
            "popcash.net", "adcash", "exoclick", "juicyads", "trafficjunky",
            "mgid.com", "taboola.com", "outbrain.com", "criteo", "zedo.com",
            "adform.net", "smartadserver", "openx.net", "rubiconproject",
            "pubmatic.com", "onclickads", "clickadu", "galaksion", "adskeeper",
            /* Vietnamese networks the novel sites actually use */
            "admicro", "adtima", "eclick", "ants.vn", "ambientplatform",
            "blueseed", "yomedia", "adsota", "novanet", "adsplay", "netlink.vn",
        )
        private fun isAdHost(host: String) =
            AD_HOSTS.any { host == it || host.endsWith(".$it") || host.contains(it) }

        /* legitimate third-party CDNs sites need; every OTHER third-party
           script or iframe is treated as an ad delivery vehicle */
        private val CDN_ALLOW = listOf(
            "googleapis.com", "gstatic.com", "cloudflare.com", "cloudflareinsights.com",
            "jsdelivr.net", "jquery.com", "unpkg.com", "bootstrapcdn.com",
            "fontawesome.com", "cdnjs.com",
        )
        private fun isAllowedCdn(host: String) =
            CDN_ALLOW.any { host == it || host.endsWith(".$it") }
    }

    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private val store by lazy { DownloadStore.of(this) }
    private var currentUrl: String = "https://truyenfull.today/"

    /* Novel URL waiting on a download folder being picked. Kept in prefs, not
       a field: the picker is a separate activity, so rotating (or the system
       reclaiming us) behind it destroys this one. The result callback is
       re-delivered on the new instance, but a plain field is gone by then —
       the folder got saved and the download the user asked for silently never
       started. */
    private var pendingDownload: String?
        get() = prefs.getString("pendingDownloadUrl", null)
        set(v) {
            prefs.edit().apply { if (v == null) remove("pendingDownloadUrl") else putString("pendingDownloadUrl", v) }.apply()
        }

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            val pending = pendingDownload
            pendingDownload = null
            if (uri != null) {
                Saf.adoptTree(this, uri)
                pending?.let { startDownload(it) }
            }
        }

    /* ---- recent domains (start screen) ---- */

    /* domain -> last access millis, kept to the 20 most recent */
    private fun domainHistory(): MutableMap<String, Long> {
        val out = LinkedHashMap<String, Long>()
        try {
            val o = org.json.JSONObject(prefs.getString("browserDomains", "{}") ?: "{}")
            for (k in o.keys()) out[k] = o.getLong(k)
        } catch (e: Exception) {}
        return out
    }

    /* What the start screen lists: EVERY supported site, most recently
       visited first — less the Vietnamese ones when English only is on.

       It used to list browsing history and nothing else, which meant a site
       became visible only after you had already found it — a newly supported
       one was reachable solely by typing its address, and nothing in the app
       ever said which sites it supports. The registry is the answer to that
       question, so the list is built from Sites.all and merely ORDERED by
       history.

       A supported site that has never been opened sorts last, in registry
       order, rather than being absent. Domains visited that no adapter claims
       keep their place at the end, so the history this screen used to be does
       not disappear from it. */
    private fun startScreenDomains(): List<String> {
        val seen = domainHistory()
        /* www.x.com and x.com are the same site to the user, and at least one
           supported host redirects between them. Both the ranking and the
           leftovers below have to agree on that, or a site sorts as unvisited
           in one and as visited in the other, and it appears twice. */
        fun sameSite(a: String, b: String) = a == b || a == "www.$b" || b == "www.$a"

        fun lastVisit(host: String) =
            seen[host] ?: seen.entries.firstOrNull { (k, _) -> sameSite(k, host) }?.value ?: 0L

        val supported = Sites.offered(EnglishOnly.enabled(this)).flatMap { it.hosts }.distinct()
        val ranked = supported.sortedWith(
            compareByDescending<String> { lastVisit(it) }
                .thenBy { supported.indexOf(it) },
        )
        /* against every site, not just those listed: a hidden one must not
           come back as a visited domain */
        val known = Sites.all.flatMap { it.hosts }
        val others = seen.entries.sortedByDescending { it.value }.map { it.key }
            .filter { h -> known.none { sameSite(it, h) } }
        return ranked + others
    }

    private fun recordDomainVisit(host: String) {
        val map = domainHistory()
        map[host] = System.currentTimeMillis()
        val trimmed = map.entries.sortedByDescending { it.value }.take(20)
        val o = org.json.JSONObject()
        for (e in trimmed) o.put(e.key, e.value)
        prefs.edit().putString("browserDomains", o.toString()).apply()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)

        val web = findViewById<WebView>(R.id.webview)
        val urlEdit = findViewById<EditText>(R.id.browseUrl)
        val downloadBtn = findViewById<Button>(R.id.browseDownload)

        /* always open at the site level: the start page of the site the
           saved URL belongs to, or the default site */
        val saved = prefs.getString("url", "") ?: ""
        val offered = Sites.offered(EnglishOnly.enabled(this))
        val defaultStart = offered.first().let { "https://${it.hosts.first()}${it.startPath}" }
        val start = try {
            val u = java.net.URI(saved)
            val site = Sites.forUrl(saved)?.takeIf { it in offered }
            if (site != null && u.host != null) "${u.scheme}://${u.host}${site.startPath}"
            else defaultStart
        } catch (e: Exception) { defaultStart }

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        /* force dark: the app theme is always dark, so darken pages too —
           algorithmic darkening on modern WebViews, legacy force-dark otherwise */
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(web.settings, true)
        } else if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            @Suppress("DEPRECATION")
            WebSettingsCompat.setForceDark(web.settings, WebSettingsCompat.FORCE_DARK_ON)
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (url != null) {
                    currentUrl = url
                    /* don't clobber the field while the user is typing in it */
                    if (!urlEdit.hasFocus()) urlEdit.setText(url)
                    findViewById<android.view.View>(R.id.recentPanel).visibility = android.view.View.GONE
                    syncDownloadButton(url)
                    syncTranslateBox(url)
                    syncLibraryBanner(url)
                    try {
                        java.net.URI(url).host?.let { if (it.isNotEmpty()) recordDomainVisit(it) }
                    } catch (e: Exception) {}
                }
            }

            /* Ad filtering: swallow requests to known ad networks, and — since
               ads arrive via scripts and iframes — any THIRD-party script or
               sub-frame that isn't a whitelisted CDN. */
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val host = request?.url?.host ?: return null
                val empty = { WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))) }
                if (isAdHost(host)) return empty()
                val curHost = try { java.net.URI(currentUrl).host } catch (e: Exception) { null }
                val curBase = curHost?.split('.')?.takeLast(2)?.joinToString(".")
                val thirdParty = curBase != null && host != curBase && !host.endsWith(".$curBase")
                if (thirdParty && !isAllowedCdn(host)) {
                    val path = (request.url.path ?: "").lowercase()
                    val accept = request.requestHeaders?.get("Accept") ?: ""
                    if (path.endsWith(".js")) return empty()                       // foreign script
                    if (!request.isForMainFrame && accept.contains("text/html")) {
                        return empty()                                             // foreign iframe
                    }
                }
                return null
            }

            /* cosmetic sweep: interstitial overlays are fixed, huge, and
               high-z — remove them and unlock scrolling; repeated because ad
               scripts often inject after load */
            override fun onPageFinished(view: WebView?, url: String?) {
                view?.evaluateJavascript(
                    """
                    (function(){
                      function sweep(){
                        try{
                          var vw=window.innerWidth, vh=window.innerHeight;
                          var els=document.querySelectorAll('div,section,aside,ins,iframe');
                          for (var i=0;i<els.length;i++){
                            var e=els[i], s=getComputedStyle(e);
                            if ((s.position==='fixed'||s.position==='sticky') && (parseInt(s.zIndex)||0)>=1000){
                              var r=e.getBoundingClientRect();
                              if (r.width*r.height > vw*vh*0.35){
                                e.remove();
                                document.body.style.overflow='auto';
                                document.documentElement.style.overflow='auto';
                              }
                            }
                          }
                        }catch(err){}
                      }
                      sweep(); setTimeout(sweep,1500); setTimeout(sweep,4000); setTimeout(sweep,8000);
                    })();
                    """.trimIndent(),
                    null,
                )
            }

            /* popup-redirect filtering: a main-frame navigation to a different
               domain that was NOT triggered by a user tap (no gesture) is the
               classic JS ad redirect — block it. Taps navigate normally. */
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request == null || !request.isForMainFrame) return false
                val host = request.url.host ?: return false
                if (isAdHost(host)) return true
                if (request.isRedirect) return false   // server-side redirects are legitimate
                val curHost = try { java.net.URI(currentUrl).host } catch (e: Exception) { null }
                return host != curHost && !request.hasGesture()
            }
        }
        /* start screen: the last 20 domains we visited, newest first. Tapping
           one opens its front page. With no history yet, load the old default
           start page directly. */
        val asked = intent.getStringExtra(EXTRA_URL)?.takeIf { it.startsWith("http") }
        when {
            asked != null -> web.loadUrl(asked)
            domainHistory().isEmpty() -> web.loadUrl(start)
            else -> showRecentPanel()
        }

        /* focusing the bar selects the whole URL, so typing replaces it
           outright the way a real address bar does */
        urlEdit.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) (v as EditText).selectAll()
        }

        /* typing a URL and hitting Go navigates the WebView */
        urlEdit.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                var u = v.text.toString().trim()
                if (u.isNotEmpty()) {
                    if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
                    web.loadUrl(u)
                    v.clearFocus()
                    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                        .hideSoftInputFromWindow(v.windowToken, 0)
                }
                true
            } else {
                false
            }
        }

        /* download runs from here — the user stays on the page they were
           reading and gets a snackbar instead of being thrown to the home
           screen; its action is the way over to the novels list */
        downloadBtn.setOnClickListener {
            val site = Sites.forUrl(currentUrl) ?: return@setOnClickListener
            /* An empty answer means this page names no novel — the site
               already uses it that way for a listing page, and truyenfullmoi
               gives it for a chapter url too, whose path carries no novel id
               and so cannot be turned into one. Starting a download on that
               would fetch a redirect to the site's home page and read it as a
               chapter list. */
            val (novel, slug) = try {
                site.normalize(currentUrl)
            } catch (e: Exception) { return@setOnClickListener }
            if (slug.isEmpty() || novel.isEmpty()) return@setOnClickListener
            prefs.edit().putString("url", novel).apply()
            startDownload(novel)
        }

        /* translate-on-download, sharing the home screen's "translate" pref.
           Ticking it with no key saved asks for one there and then. */
        findViewById<CheckBox>(R.id.browseTranslate).setOnCheckedChangeListener(translateListener)

        /* Only while this screen is visible: from the back stack, the status
           tick below ran a registry read every few seconds for the whole
           length of any download, for a screen nobody could see. Both
           refreshes only re-read the current state, so the values replayed
           at each restart simply catch the screen up. */
        var lastSync = 0L
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                /* follow the service so the button flips as this novel
                   starts, gets queued behind another, or finishes —
                   including the download we just started from here */
                launch {
                    DownloadService.activeSlugFlow.collectLatest { refreshDownloadButton() }
                }
                launch {
                    DownloadService.queuedSlugsFlow.collectLatest { refreshDownloadButton() }
                }
                /* chapters landing don't move either flow, but they change
                   what the banner should say and where it should go —
                   statusFlow ticks per chapter, so ride that, throttled */
                launch {
                    DownloadService.statusFlow.collectLatest {
                        val now = System.currentTimeMillis()
                        if (now - lastSync < 3_000) return@collectLatest
                        lastSync = now
                        refreshDownloadButton()
                    }
                }
            }
        }

        /* header back exits straight to the domain list, and off the list
           leaves browser mode; the system back button is the one that walks
           page history */
        findViewById<android.widget.TextView>(R.id.browseBack).setOnClickListener {
            if (findViewById<android.view.View>(R.id.recentPanel).visibility == android.view.View.VISIBLE) {
                finish()
            } else {
                showRecentPanel()
            }
        }
    }

    /* show the recent-domains start screen, rebuilt fresh so just-visited
       domains appear. The address bar stays up — cleared back to its hint, so
       a URL can be typed here instead of only tapped from the list */
    private fun showRecentPanel() {
        val web = findViewById<WebView>(R.id.webview)
        val history = startScreenDomains()
        val list = findViewById<android.widget.ListView>(R.id.recentList)
        val englishOnly = EnglishOnly.enabled(this)
        /* a supported site shows what it offers and the language it
           publishes in; a visited domain no site claims shows its name alone */
        list.adapter = object : android.widget.ArrayAdapter<String>(
            this, R.layout.item_site, R.id.siteName, history,
        ) {
            override fun getView(
                position: Int,
                convertView: android.view.View?,
                parent: android.view.ViewGroup,
            ): android.view.View {
                val v = super.getView(position, convertView, parent)
                val site = Sites.forUrl("https://${history[position]}/")
                val shown = if (site == null) View.GONE else View.VISIBLE
                v.findViewById<android.widget.TextView>(R.id.siteBlurb).apply {
                    text = site?.blurb
                    visibility = shown
                }
                v.findViewById<android.widget.TextView>(R.id.siteLanguage).apply {
                    text = if (site?.english == true) "EN" else "VN"
                    /* every listed site is English then, so it says nothing */
                    visibility = if (englishOnly) View.GONE else shown
                }
                return v
            }
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            val host = history[pos]
            web.loadUrl("https://$host" + (Sites.forUrl("https://$host/")?.startPath ?: "/"))
        }
        findViewById<EditText>(R.id.browseUrl).setText("")
        findViewById<Button>(R.id.browseDownload).isEnabled = false
        /* no page open, so nothing to translate or to already own */
        findViewById<View>(R.id.browseTranslate).visibility = View.GONE
        findViewById<View>(R.id.libraryBanner).visibility = View.GONE
        findViewById<android.view.View>(R.id.recentPanel).visibility = android.view.View.VISIBLE
    }

    /* ---- download button ---- */

    /* slug key of the novel the given page belongs to, "" when it isn't one */
    private fun slugKeyFor(url: String): String {
        val site = Sites.forUrl(url) ?: return ""
        return try {
            val (base, slug) = site.normalize(url)
            if (slug.isEmpty()) "" else Sites.slugKey(base)
        } catch (e: Exception) { "" }
    }

    /* re-sync button and banner for the page that's open; on the start
       screen there's no page, and showRecentPanel already parked both */
    private fun refreshDownloadButton() {
        if (findViewById<View>(R.id.recentPanel).visibility == View.VISIBLE) return
        syncDownloadButton(currentUrl)
        syncLibraryBanner(currentUrl)
    }

    /* the button goes dead while this novel is downloading or waiting its
       turn, so tapping it can't start a second job for the same novel */
    private fun syncDownloadButton(url: String) {
        val btn = findViewById<Button>(R.id.browseDownload)
        /* No site, or a site that says this page names no novel — a genre
           listing, or a chapter url on a site whose chapter paths carry no
           novel id. Either way there is nothing to download from here. */
        if (Sites.forUrl(url) == null || slugKeyFor(url).isEmpty()) {
            btn.isEnabled = false
            btn.text = "↓"
            return
        }
        val busy = fetchingBook || DownloadService.isBusy(slugKeyFor(url))
        btn.isEnabled = !busy
        btn.text = if (busy) "⋯" else "↓"
    }

    /* ---- translate toggle ---- */

    private val translateListener = CompoundButton.OnCheckedChangeListener { btn, checked ->
        if (checked && apiKey().isEmpty()) {
            /* can't translate without a key — ask for one rather than
               silently failing at download time */
            promptForApiKey(
                onSaved = { prefs.edit().putBoolean("translate", true).apply() },
                onCancel = { btn.isChecked = false },
            )
        } else {
            prefs.edit().putBoolean("translate", checked).apply()
        }
    }

    private fun apiKey() = (prefs.getString("apiKey", "") ?: "").trim()

    /* the box tracks the saved preference, except on English sites where
       there is nothing to translate — there it's off and untouchable */
    private fun syncTranslateBox(url: String) {
        val box = findViewById<CheckBox>(R.id.browseTranslate)
        /* nothing downloadable here, so nothing to offer translating */
        val site = Sites.forUrl(url)
        if (site == null || EnglishOnly.enabled(this)) { box.visibility = View.GONE; return }
        val english = site.english
        box.visibility = View.VISIBLE
        /* detach while setting isChecked so syncing doesn't count as a tick */
        box.setOnCheckedChangeListener(null)
        box.isEnabled = !english
        box.isChecked = !english && prefs.getBoolean("translate", false)
        box.text = if (english) "Translate to English — already in English" else "Translate to English"
        box.alpha = if (english) 0.5f else 1f
        box.setOnCheckedChangeListener(translateListener)
    }

    /* key prompt, same prefs["apiKey"] the Settings screen writes */
    private fun promptForApiKey(onSaved: () -> Unit, onCancel: () -> Unit) {
        val view = layoutInflater.inflate(R.layout.dialog_api_key, null)
        val input = view.findViewById<EditText>(R.id.dialogApiKey)
        input.setText(prefs.getString("apiKey", ""))
        view.findViewById<TextView>(R.id.dialogApiKeyLink).setOnClickListener {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://console.anthropic.com/settings/keys")),
                )
            } catch (e: Exception) {}
        }
        AlertDialog.Builder(this)
            .setTitle("Anthropic API key")
            .setMessage("Translation needs your Anthropic API key. It costs money, charged to your Anthropic account.")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val k = input.text.toString().trim()
                prefs.edit().putString("apiKey", k).apply()
                if (k.isEmpty()) onCancel() else onSaved()
            }
            .setNegativeButton("Cancel") { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
    }

    /* ---- download ---- */

    /* mirrors the home screen's gates (folder, garbage mark, API key) but
       keeps the user on the page; the engine itself skips translating a
       source that's already English, so there's no language pre-check here */
    private fun startDownload(url: String) {
        /* the button is disabled while this novel is in flight; re-check
           anyway so a stale tap (or the folder-picker resume) can't queue it
           a second time */
        if (DownloadService.isBusy(Sites.slugKey(url))) {
            refreshDownloadButton()
            return
        }
        val tree = prefs.getString("tree", null)
        if (tree == null) {
            pendingDownload = url
            pickFolder.launch(null)
            return
        }
        val slugKey = Sites.slugKey(url)
        if (Garbage.isMarked(prefs, slugKey)) {
            /* re-enter, now past this gate */
            Garbage.confirmRedownload(this, prefs, slugKey) { startDownload(url) }
            return
        }
        val box = findViewById<CheckBox>(R.id.browseTranslate)
        val translate = box.isEnabled && box.isChecked && !EnglishOnly.enabled(this)
        val key = apiKey()
        if (translate && key.isEmpty()) {
            promptForApiKey(onSaved = { startDownload(url) }, onCancel = {})
            return
        }
        val site = Sites.forUrl(url)
        if (site != null && site.servesFiles) {
            fetchBookFile(site, url, tree) { DownloadService.request(this, url, tree, translate, key) }
            return
        }
        DownloadService.request(this, url, tree, translate, key)
        afterRequest()
    }

    /* A site that turns the app's own requests away still answers this
       browser, which is showing its page: fetch the book page and its file
       from here (PageFetch), leave them for the download (BookFiles), and
       only then start it. */
    private fun fetchBookFile(site: Site, url: String, tree: String, request: () -> Unit) {
        val (base, slug) = site.normalize(url)
        val btn = findViewById<Button>(R.id.browseDownload)
        btn.isEnabled = false
        btn.text = "⋯"
        val fetch = PageFetch(findViewById(R.id.webview))
        // set before the first suspension, so a page change meanwhile cannot re-enable the button
        fetchingBook = true
        lifecycleScope.launch {
            /* the download says so itself for a book already saved, without
               fetching anything, so there is nothing to fetch for it here */
            val saved = withContext(Dispatchers.IO) {
                try { BookFiles.alreadySaved(store, tree, slug) } catch (e: Exception) { false }
            }
            if (saved) {
                fetchingBook = false
                request()
                afterRequest()
                return@launch
            }
            showBanner("Getting the book…") {}
            try {
                val page = fetch.text(base)
                val bookRequest = page?.let {
                    withContext(Dispatchers.Default) { site.bookFile(org.jsoup.Jsoup.parse(it, base)) }
                }
                val file = bookRequest?.let { fetch.bytes(it) }
                val failure = when {
                    page == null || (bookRequest != null && file == null) ->
                        "Couldn't get this book from the site — try again in a moment"
                    bookRequest == null -> "This page has no book to download"
                    else -> null
                }
                if (failure != null) {
                    showBanner(failure) {}
                    return@launch
                }
                val staged = withContext(Dispatchers.IO) {
                    try {
                        BookFiles.stage(applicationContext, slug, page!!, file!!)
                        true
                    } catch (e: java.io.IOException) { false }
                }
                if (!staged) {
                    showBanner("Couldn't save this book on the phone — is it full?") {}
                    return@launch
                }
                request()
                afterRequest()
            } finally {
                fetchingBook = false
                syncDownloadButton(currentUrl)
            }
        }
    }

    /* While the browser fetches a book, the button stays dead even on a
       page the user moves to: a second tap would fetch it all again. */
    private var fetchingBook = false

    private fun afterRequest() {
        /* Say so in the banner straight away. The service publishes its own
           state a moment later and the flow collectors correct this if it
           landed differently; the button follows the same way, but disable it
           here so a fast second tap has nothing to hit. */
        showBusyBanner(active = !DownloadService.runningFlow.value)
        findViewById<Button>(R.id.browseDownload).let {
            it.isEnabled = false
            it.text = "⋯"
        }
    }

    /* ---- library / download banner ---- */

    private fun showBanner(text: String, onTap: () -> Unit) {
        val banner = findViewById<TextView>(R.id.libraryBanner)
        banner.text = text
        banner.visibility = View.VISIBLE
        banner.setOnClickListener { onTap() }
    }

    private fun openNovels() = startActivity(Intent(this, NovelListActivity::class.java))

    private fun openChapters(dir: String, title: String, slug: String) = startActivity(
        Intent(this, ChapterListActivity::class.java)
            .putExtra("dir", dir).putExtra("title", title).putExtra("slug", slug),
    )

    private fun busyText(active: Boolean, chapters: Int): String {
        val what = if (active) "Downloading this novel" else "Queued for download"
        return if (chapters > 0) "$what — $chapters chapter(s) ready, tap to open"
        else "$what — tap to open your novels"
    }

    /* the banner as it reads before we know what's on disk — used the moment
       a download is started, when nothing has landed yet */
    private fun showBusyBanner(active: Boolean) =
        showBanner(busyText(active, 0)) { openNovels() }

    /* The page the banner was last synced for. */
    private var bannerUrl: String? = null

    /* Show the banner for the open page and point the tap where it's most
       useful: this novel's chapter list once ANY chapter is on disk (it
       fills in as more arrive), the novels list while it's still starting.

       Not hidden up front. This runs on every download tick, and the banner
       is a row above the WebView: hiding it and showing it again after the
       lookup made the page jump up and down every few seconds on a novel
       you already own while another one downloaded. Every exit that ends
       with no banner hides it itself; a banner left from ANOTHER page is
       hidden at once, so it can never point at the novel you just left
       while this page's lookup runs. */
    private fun syncLibraryBanner(url: String) {
        val banner = findViewById<TextView>(R.id.libraryBanner)
        if (url != bannerUrl) banner.visibility = View.GONE
        bannerUrl = url
        val site = Sites.forUrl(url)
        if (site == null) { banner.visibility = View.GONE; return }
        /* downloading right now takes precedence over "you already have it":
           it's the newer truth, and re-downloading for new chapters is both */
        val busy = DownloadService.isBusy(slugKeyFor(url))
        val active = DownloadService.isActive(slugKeyFor(url))
        if (busy) showBusyBanner(active)
        /* every way out below that shows nothing new: a busy novel keeps the
           banner just put up, anything else has none */
        fun noBanner() { if (!busy) banner.visibility = View.GONE }

        val folder = prefs.getString("tree", null) ?: return noBanner()
        val (base, slug) = try { site.normalize(url) } catch (e: Exception) { return noBanner() }
        if (slug.isEmpty()) return noBanner()             // a listing page, not a novel
        val slugKey = Sites.slugKey(base)
        if (slugKey.isEmpty()) return noBanner()
        /* garbage-marked novels aren't in the list, so don't advertise them —
           though one being downloaded right now still earns its banner */
        if (!busy && Garbage.isMarked(prefs, slugKey)) return noBanner()

        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                try {
                    val rec = store.novels(folder).firstOrNull {
                        Ownership.normKey(it.slug) == slugKey
                    } ?: return@withContext null
                    val dir = store.dirNameOrGuess(folder, rec.slug, rec.title)
                    Triple(rec, dir, store.chapterCount(folder, rec.slug))
                } catch (e: Exception) { null }
            }
            /* the page may have moved on while the lookup ran — the call for
               the new page owns the banner now */
            if (currentUrl != url) return@launch
            if (found == null) return@launch noBanner()
            val (rec, dir, chapters) = found
            val title = rec.title.ifEmpty { rec.slug }
            when {
                /* something's on disk already → send them to it */
                busy && chapters > 0 ->
                    showBanner(busyText(active, chapters)) { openChapters(dir, title, rec.slug) }
                busy -> {}   // banner's already up, still pointing at the list
                else -> showBanner("Already in your novels — tap to open it") {
                    openChapters(dir, title, rec.slug)
                }
            }
        }
    }

    override fun onBackPressed() {
        /* on the domain list the system back exits browser mode */
        if (findViewById<android.view.View>(R.id.recentPanel).visibility == android.view.View.VISIBLE) {
            super.onBackPressed()
            return
        }
        val web = findViewById<WebView>(R.id.webview)
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
