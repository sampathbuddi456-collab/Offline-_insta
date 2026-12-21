package com.local.reelcache

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import androidx.fragment.app.Fragment

class WebFragment : Fragment() {

    private var webView: WebView? = null
    private lateinit var progressBar: ProgressBar
    private var defaultUserAgent: String = ""
    private var inBackgroundMode = true

    private val batchPollHandler = Handler(Looper.getMainLooper())
    private var stalledPollCount = 0
    private var lastCapturedAtMs = 0L

    private val batchPollRunnable = object : Runnable {
        override fun run() {
            val wv = webView ?: return
            val ctx = context ?: return

            if (ReelCacheManager.isDataLimitReached(ctx)) {
                ReelCacheManager.stopBatchPreload()
                stopAutoPreload()
                DownloadForegroundService.stop(ctx)
                return
            }

            if (ReelCacheManager.getBatchRemaining() <= 0) {
                stopAutoPreload()
                return
            }

            wv.onResume()
            wv.resumeTimers()

            val idleMs = System.currentTimeMillis() - lastCapturedAtMs
            if (lastCapturedAtMs > 0L && idleMs > 5000L) {
                stalledPollCount++
            }

            // If 8 consecutive polls (~24s) capture nothing, reload /reels/ to unstick pagination
            if (stalledPollCount >= 8) {
                stalledPollCount = 0
                lastCapturedAtMs = System.currentTimeMillis()
                wv.loadUrl("https://www.instagram.com/reels/")
                batchPollHandler.postDelayed(this, 3500L)
                return
            }

            wv.evaluateJavascript(
                """
                (function() {
                    window.__batchPreloadActive = true;
                    if (window.__scanFeedScripts) window.__scanFeedScripts();
                    var vh = Math.max(window.innerHeight || 0, 640);
                    var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
                    vids.sort(function(a, b) { return a.getBoundingClientRect().top - b.getBoundingClientRect().top; });
                    var currentIdx = -1;
                    for (var i = 0; i < vids.length; i++) {
                        var r = vids[i].getBoundingClientRect();
                        if (r.height > 120 && r.top >= -120 && r.top < vh * 0.6) { currentIdx = i; break; }
                    }
                    if (currentIdx >= 0 && currentIdx + 1 < vids.length) {
                        var nextVid = vids[currentIdx + 1];
                        nextVid.scrollIntoView({ behavior: 'auto', block: 'center' });
                        if (!window.__webTabVisible) nextVid.muted = true;
                        nextVid.play().catch(function() {});
                    } else {
                        var advanced = false;
                        var all = document.querySelectorAll('div, main, section');
                        for (var j = 0; j < all.length; j++) {
                            var el = all[j];
                            var st = window.getComputedStyle(el);
                            if ((st.overflowY === 'scroll' || st.overflowY === 'auto') &&
                                el.scrollHeight > el.clientHeight + 150 &&
                                el.clientHeight >= vh * 0.5) {
                                el.scrollTop += Math.max(el.clientHeight, vh);
                                advanced = true;
                                break;
                            }
                        }
                        if (!advanced) window.scrollBy(0, vh);
                    }
                    if (!window.__webTabVisible) {
                        var allVids = document.querySelectorAll('video');
                        for (var k = 0; k < allVids.length; k++) allVids[k].muted = true;
                    }
                })();
                """.trimIndent(),
                null
            )
            batchPollHandler.postDelayed(this, 3000L)
        }
    }
    private val passiveObserverScript = """
        (function() {
            if (window.__reelObserverInstalled) return;
            window.__reelObserverInstalled = true;

            var sentFeedBaseKeys = {};
            var seenBaseKeys = {};
            var activeVideo = null;
            var lastPath = window.location.pathname;
            window.__webTabVisible = false;
            window.__batchPreloadActive = false;
            window.__userInteracted = false;

            window.__resetCapturedHistory = function() { sentFeedBaseKeys = {}; };

            function normalizeUrl(url) {
                if (!url || typeof url !== 'string') return '';
                return url.replace(/\\u0026/g, '&').replace(/\\\//g, '/').replace(/&amp;/g, '&');
            }

            function isMediaUrl(url) {
                if (!url || typeof url !== 'string') return false;
                if (url.indexOf('http') !== 0) return false;
                if (url.indexOf('.jpg') !== -1 || url.indexOf('.webp') !== -1 || url.indexOf('.png') !== -1) return false;
                return url.indexOf('.mp4') !== -1 ||
                       (url.indexOf('cdninstagram') !== -1 && url.indexOf('video') !== -1) ||
                       (url.indexOf('fbcdn') !== -1 && url.indexOf('video') !== -1);
            }

            function queueFeedMediaUrl(rawUrl) {
                var clean = normalizeUrl(rawUrl);
                if (!isMediaUrl(clean)) return;
                var baseKey = clean.split('?')[0];
                if (seenBaseKeys[baseKey] || sentFeedBaseKeys[baseKey]) return;
                sentFeedBaseKeys[baseKey] = true;
                try { window.ReelBridge.onVideoUrl(clean); } catch (e) {}
            }

            function markDirectUrlAsSeen(rawUrl) {
                var clean = normalizeUrl(rawUrl);
                if (!isMediaUrl(clean)) return;
                var baseKey = clean.split('?')[0];
                if (seenBaseKeys[baseKey]) return;
                seenBaseKeys[baseKey] = true;
                try { window.ReelBridge.onSeenVideoUrl(clean); } catch (e) {}
            }

            function extractUrlsFromText(text) {
                if (!text || typeof text !== 'string') return;
                if (text.indexOf('cdninstagram') === -1 && text.indexOf('fbcdn') === -1) return;
                var matches = text.match(/https?:\\\/\\\/[^"'\s<>]+\.mp4[^"'\s<>]*|https?:\/\/[^"'\s<>]+\.mp4[^"'\s<>]*/g);
                if (matches) {
                    for (var i = 0; i < matches.length; i++) queueFeedMediaUrl(matches[i]);
                }
            }

            window.__scanFeedScripts = function() {
                try {
                    var scripts = document.querySelectorAll('script[type="application/json"], script:not([src])');
                    for (var i = 0; i < scripts.length; i++) {
                        var s = scripts[i];
                        if (s.__reelScanned) continue;
                        var content = s.textContent || '';
                        if (content.length > 200 && content.indexOf('.mp4') !== -1) {
                            s.__reelScanned = true;
                            extractUrlsFromText(content);
                        }
                    }
                } catch (e) {}
            };

            window.__scanFeedScripts();

            try {
                var domObserver = new MutationObserver(function() { window.__scanFeedScripts(); });
                if (document.documentElement) domObserver.observe(document.documentElement, { childList: true, subtree: true });
            } catch (e) {}
            if (window.fetch) {
                var origFetch = window.fetch;
                window.fetch = function() {
                    return origFetch.apply(this, arguments).then(function(response) {
                        try {
                            var ct = response.headers && response.headers.get('content-type');
                            if (ct && (ct.indexOf('json') !== -1 || ct.indexOf('text') !== -1)) {
                                response.clone().text().then(extractUrlsFromText).catch(function() {});
                            }
                        } catch (e) {}
                        return response;
                    });
                };
            }

            if (window.XMLHttpRequest) {
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.send = function() {
                    this.addEventListener('load', function() {
                        try {
                            if (typeof this.responseText === 'string') extractUrlsFromText(this.responseText);
                        } catch (e) {}
                    });
                    return origSend.apply(this, arguments);
                };
            }

            function drainResourceEntries() {
                try {
                    var entries = performance.getEntriesByType('resource');
                    for (var i = 0; i < entries.length; i++) queueFeedMediaUrl(entries[i].name);
                    if (entries.length > 60 && performance.clearResourceTimings) performance.clearResourceTimings();
                } catch (e) {}
            }

            if (typeof PerformanceObserver !== 'undefined') {
                try {
                    var observer = new PerformanceObserver(function(list) {
                        var entries = list.getEntries();
                        for (var i = 0; i < entries.length; i++) queueFeedMediaUrl(entries[i].name);
                        if (performance.clearResourceTimings) performance.clearResourceTimings();
                    });
                    observer.observe({ entryTypes: ['resource'] });
                } catch (e) {}
            }

            function isVideoVisible(v) {
                if (!v || v.paused || v.readyState < 2) return false;
                var r = v.getBoundingClientRect();
                var vh = window.innerHeight || document.documentElement.clientHeight;
                return r.width >= 120 && r.height >= 180 && (Math.min(vh, r.bottom) - Math.max(0, r.top)) >= 180;
            }

            setInterval(function() {
                if (window.location.pathname !== lastPath) { lastPath = window.location.pathname; activeVideo = null; }
                window.__scanFeedScripts();
                drainResourceEntries();

                if (!window.__webTabVisible) {
                    var allVids = document.querySelectorAll('video');
                    for (var i = 0; i < allVids.length; i++) {
                        allVids[i].muted = true;
                        if (!window.__batchPreloadActive) allVids[i].pause();
                    }
                    return;
                }

                var videos = document.querySelectorAll('video');
                for (var j = 0; j < videos.length; j++) {
                    var v = videos[j];
                    if (isVideoVisible(v)) {
                        if (v !== activeVideo) { activeVideo = v; }
                        if (v.muted) v.muted = false;
                        if (window.__userInteracted && v.currentTime >= 3.0) {
                            var src = v.currentSrc || v.src || '';
                            if (src.indexOf('http') === 0) markDirectUrlAsSeen(src);
                        }
                        break;
                    }
                }
            }, 400);
        })();
    """.trimIndent()
    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val view = inflater.inflate(R.layout.fragment_web, container, false)
        progressBar = view.findViewById(R.id.web_progress)
        webView = view.findViewById(R.id.instagram_webview)
        webView?.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        webView?.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                webView?.evaluateJavascript("window.__userInteracted = true;", null)
            }
            false
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        webView?.let { cookieManager.setAcceptThirdPartyCookies(it, true) }

        webView?.settings?.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            defaultUserAgent = userAgentString
        }

        webView?.addJavascriptInterface(ReelJsBridge(), "ReelBridge")
        ReelCacheManager.onSilentReelRetryListener = {
            webView?.evaluateJavascript("if (window.__resetCapturedHistory) window.__resetCapturedHistory();", null)
        }

        webView?.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }

        webView?.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(passiveObserverScript, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val isBatch = ReelCacheManager.getBatchRemaining() > 0
                val isVisible = !inBackgroundMode
                view?.evaluateJavascript(passiveObserverScript, null)
                view?.evaluateJavascript(
                    "window.__batchPreloadActive = $isBatch; window.__webTabVisible = $isVisible; if (window.__scanFeedScripts) window.__scanFeedScripts();",
                    null
                )
                CookieManager.getInstance().flush()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val targetUrl = request?.url?.toString() ?: return false
                return !(targetUrl.startsWith("http://") || targetUrl.startsWith("https://"))
            }
        }

        if (savedInstanceState == null) {
            webView?.loadUrl("https://www.instagram.com/reels/")
        }
        return view
    }
    fun setBackgroundMode(inBackground: Boolean) {
        inBackgroundMode = inBackground
        val wv = webView ?: return
        wv.onResume()
        wv.resumeTimers()
        val isVisible = !inBackground
        val pauseFlag = inBackground && ReelCacheManager.getBatchRemaining() == 0
        wv.evaluateJavascript(
            """
            (function() {
                window.__webTabVisible = $isVisible;
                var videos = document.querySelectorAll('video');
                for (var i = 0; i < videos.length; i++) {
                    if ($inBackground) {
                        videos[i].muted = true;
                        if ($pauseFlag) videos[i].pause();
                    }
                }
            })();
            """.trimIndent(),
            null
        )
    }

    override fun onPause() {
        super.onPause()
        val ctx = context
        val keepRunning = ctx != null &&
            ReelCacheManager.getBatchRemaining() > 0 &&
            !ReelCacheManager.isDataLimitReached(ctx)
        if (!keepRunning) {
            webView?.evaluateJavascript(
                "var v = document.querySelectorAll('video'); for (var i = 0; i < v.length; i++) { v[i].pause(); v[i].muted = true; }",
                null
            )
        }
    }

    fun startAutoPreload10() {
        val wv = webView ?: return
        val ctx = context ?: return
        if (ReelCacheManager.isDataLimitReached(ctx)) {
            ReelCacheManager.stopBatchPreload()
            DownloadForegroundService.stop(ctx)
            return
        }

        batchPollHandler.removeCallbacks(batchPollRunnable)
        stalledPollCount = 0
        lastCapturedAtMs = System.currentTimeMillis()

        wv.onResume()
        wv.resumeTimers()
        wv.evaluateJavascript(
            "window.__batchPreloadActive = true; window.__webTabVisible = ${!inBackgroundMode}; if (window.__scanFeedScripts) window.__scanFeedScripts();",
            null
        )

        if (!(wv.url ?: "").contains("/reels")) {
            wv.loadUrl("https://www.instagram.com/reels/")
            batchPollHandler.postDelayed(batchPollRunnable, 3500L)
        } else {
            batchPollHandler.postDelayed(batchPollRunnable, 1500L)
        }
    }

    fun stopAutoPreload() {
        stalledPollCount = 0
        batchPollHandler.removeCallbacks(batchPollRunnable)
        webView?.evaluateJavascript(
            "window.__batchPreloadActive = false; if (${inBackgroundMode}) { var v = document.querySelectorAll('video'); for (var i = 0; i < v.length; i++) { v[i].pause(); v[i].muted = true; } }",
            null
        )
    }

    fun loadStoryTrayUsers() {}
    fun fetchStoriesAnonymously(username: String, userId: String = "") {}

    fun canGoBack(): Boolean = webView?.canGoBack() == true
    fun goBack() { webView?.goBack() }

    override fun onDestroyView() {
        ReelCacheManager.onSilentReelRetryListener = null
        stopAutoPreload()
        webView?.destroy()
        webView = null
        super.onDestroyView()
    }

    inner class ReelJsBridge {
        @JavascriptInterface
        fun onVideoUrl(url: String) {
            lastCapturedAtMs = System.currentTimeMillis()
            stalledPollCount = 0
            context?.let { ReelCacheManager.enqueueDownload(it, url, defaultUserAgent) }
        }

        @JavascriptInterface
        fun onSeenVideoUrl(url: String) {
            context?.let { ReelCacheManager.markAsSeenAndDelete(it, url) }
        }
    }
}
