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
    private var initialFeedSyncStarted = false

    private val batchPollHandler = Handler(Looper.getMainLooper())
    private var batchNudgeCount = 0

    private val batchPollRunnable = object : Runnable {
        override fun run() {
            val wv = webView ?: return
            if (ReelCacheManager.getBatchRemaining() <= 0 || batchNudgeCount >= 45) {
                stopAutoPreload()
                return
            }
            wv.onResume()
            wv.resumeTimers()
            wv.evaluateJavascript(
                """
                (function() {
                    window.__batchPreloadActive = true;
                    if (window.__scanFeedScripts) window.__scanFeedScripts();
                    var now = Date.now();
                    if (!window.__lastMediaCaptureTime || (now - window.__lastMediaCaptureTime) > 2500) {
                        var vh = Math.max(window.innerHeight || 0, 640);
                        var advanced = false;
                        var all = document.querySelectorAll('div, main, section');
                        for (var i = 0; i < all.length; i++) {
                            var el = all[i];
                            var st = window.getComputedStyle(el);
                            if ((st.overflowY === 'scroll' || st.overflowY === 'auto') &&
                                el.scrollHeight > el.clientHeight + 150 &&
                                el.clientHeight >= vh * 0.5) {
                                var step = Math.max(el.clientHeight, vh);
                                el.scrollTop += step;
                                advanced = true;
                                break;
                            }
                        }
                        if (!advanced) {
                            window.scrollBy(0, vh);
                        }
                        var target = document.elementFromPoint(180, Math.floor(vh / 2)) || document.body;
                        try {
                            target.dispatchEvent(new WheelEvent('wheel', { deltaY: vh, bubbles: true, cancelable: true }));
                        } catch (e) {}
                        try {
                            document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', keyCode: 40, which: 40, bubbles: true }));
                        } catch (e) {}
                        window.__lastMediaCaptureTime = now;
                    }
                    if (!window.__webTabVisible) {
                        var vids = document.querySelectorAll('video');
                        for (var j = 0; j < vids.length; j++) {
                            vids[j].muted = true;
                        }
                    }
                })();
                """.trimIndent(),
                null
            )
            batchNudgeCount++
            batchPollHandler.postDelayed(this, 3000L)
        }
    }

    private val passiveObserverScript = """
        (function() {
            if (window.__reelObserverInstalled) return;
            window.__reelObserverInstalled = true;

            var sentFeedBaseKeys = {};
            var seenBaseKeys = {};
            var recentResourceChunks = [];
            var activeVideo = null;
            var activeStartTime = 0;
            var lastPath = window.location.pathname;
            window.__webTabVisible = true;
            window.__batchPreloadActive = false;
            window.__lastMediaCaptureTime = 0;
            window.__userInteracted = false;

            window.__resetCapturedHistory = function() {
                sentFeedBaseKeys = {};
            };

            function normalizeUrl(url) {
                if (!url || typeof url !== 'string') return '';
                return url
                    .replace(/\\u0026/g, '&')
                    .replace(/\\\//g, '/')
                    .replace(/&amp;/g, '&');
            }

            function isMediaUrl(url) {
                if (!url || typeof url !== 'string') return false;
                if (url.indexOf('http') !== 0) return false;
                if (url.indexOf('.jpg') !== -1 || url.indexOf('.webp') !== -1 || url.indexOf('.png') !== -1) return false;
                return url.indexOf('.mp4') !== -1 ||
                       (url.indexOf('cdninstagram') !== -1 && url.indexOf('video') !== -1) ||
                       (url.indexOf('fbcdn') !== -1 && url.indexOf('video') !== -1);
            }

            // Queue any feed Reel/video URL discovered in JSON or embedded page scripts without needing playback
            function queueUnseenFeedUrl(rawUrl) {
                var clean = normalizeUrl(rawUrl);
                if (!isMediaUrl(clean)) return;
                var baseKey = clean.split('?')[0];
                if (seenBaseKeys[baseKey] || sentFeedBaseKeys[baseKey]) return;
                sentFeedBaseKeys[baseKey] = true;
                window.__lastMediaCaptureTime = Date.now();
                try {
                    window.ReelBridge.onVideoUrl(clean);
                } catch (e) {}
            }

            function markUrlAsSeen(rawUrl) {
                var clean = normalizeUrl(rawUrl);
                if (!isMediaUrl(clean)) return;
                var baseKey = clean.split('?')[0];
                if (seenBaseKeys[baseKey]) return;
                seenBaseKeys[baseKey] = true;
                try {
                    window.ReelBridge.onSeenVideoUrl(clean);
                } catch (e) {}
            }

            function extractUrlsFromText(text) {
                if (!text || typeof text !== 'string') return;
                if (text.indexOf('cdninstagram') === -1 && text.indexOf('fbcdn') === -1) return;
                var matches = text.match(/https?:\\\/\\\/[^"'\s<>]+\.mp4[^"'\s<>]*|https?:\/\/[^"'\s<>]+\.mp4[^"'\s<>]*/g);
                if (!matches) return;
                for (var i = 0; i < matches.length; i++) {
                    queueUnseenFeedUrl(matches[i]);
                }
            }

            // Scan Instagram's SSR <script type="application/json"> tags for initial Home & Reels feed videos
            window.__scanFeedScripts = function() {
                try {
                    var scripts = document.querySelectorAll('script[type="application/json"], script:not([src])');
                    for (var i = 0; i < scripts.length; i++) {
                        var s = scripts[i];
                        if (s.__reelScanned) continue;
                        var content = s.textContent || '';
                        if (content.length > 200 && (content.indexOf('.mp4') !== -1 || content.indexOf('video_versions') !== -1)) {
                            s.__reelScanned = true;
                            extractUrlsFromText(content);
                        }
                    }
                } catch (e) {}
            };

            window.__scanFeedScripts();

            // Watch for newly injected feed script payloads
            try {
                var domObserver = new MutationObserver(function() {
                    window.__scanFeedScripts();
                });
                if (document.documentElement) {
                    domObserver.observe(document.documentElement, { childList: true, subtree: true });
                }
            } catch (e) {}

            // Intercept fetch() API responses from Home timeline & Reels feed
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

            // Intercept XMLHttpRequest API responses
            if (window.XMLHttpRequest) {
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.send = function() {
                    this.addEventListener('load', function() {
                        try {
                            if (typeof this.responseText === 'string') {
                                extractUrlsFromText(this.responseText);
                            }
                        } catch (e) {}
                    });
                    return origSend.apply(this, arguments);
                };
            }

            function recordResourceChunk(url) {
                var clean = normalizeUrl(url);
                if (!isMediaUrl(clean)) return;
                var baseKey = clean.split('?')[0];
                var now = Date.now();
                recentResourceChunks.push({ baseKey: baseKey, url: clean, time: now });
                if (recentResourceChunks.length > 80) {
                    recentResourceChunks.shift();
                }
                // Also capture media streams loaded in background when user hasn't watched them
                if (!window.__userInteracted || !window.__webTabVisible) {
                    queueUnseenFeedUrl(clean);
                }
            }

            function drainResourceEntries() {
                try {
                    var entries = performance.getEntriesByType('resource');
                    for (var i = 0; i < entries.length; i++) {
                        recordResourceChunk(entries[i].name);
                    }
                    if (entries.length > 60 && performance.clearResourceTimings) {
                        performance.clearResourceTimings();
                    }
                } catch (e) {}
            }

            if (typeof PerformanceObserver !== 'undefined') {
                try {
                    var observer = new PerformanceObserver(function(list) {
                        var entries = list.getEntries();
                        for (var i = 0; i < entries.length; i++) {
                            recordResourceChunk(entries[i].name);
                        }
                        if (performance.clearResourceTimings) {
                            performance.clearResourceTimings();
                        }
                    });
                    observer.observe({ entryTypes: ['resource'] });
                } catch (e) {}
            }

            function ensureUnmutedIfForeground(v) {
                if (!v || !window.__webTabVisible) return;
                try {
                    if (v.muted) v.muted = false;
                    if (v.volume < 1.0) v.volume = 1.0;
                } catch (e) {}

                if (!v.__unmuteBtnChecked) {
                    v.__unmuteBtnChecked = true;
                    try {
                        var muteIcons = document.querySelectorAll('[aria-label*="Audio is muted"], [aria-label*="Unmute"]');
                        for (var i = 0; i < muteIcons.length; i++) {
                            var btn = muteIcons[i].closest('button, [role="button"]') || muteIcons[i];
                            var r = btn.getBoundingClientRect();
                            if (r.width > 0 && r.height > 0 && r.top >= 0 && r.bottom <= (window.innerHeight || 900)) {
                                btn.click();
                                break;
                            }
                        }
                    } catch (e) {}
                }
            }

            function isVideoActuallyVisible(v) {
                if (!v || v.paused || v.readyState < 2) return false;
                var rect = v.getBoundingClientRect();
                if (rect.width < 120 || rect.height < 180) return false;

                var vw = window.innerWidth || document.documentElement.clientWidth;
                var vh = window.innerHeight || document.documentElement.clientHeight;
                var visibleTop = Math.max(0, rect.top);
                var visibleBottom = Math.min(vh, rect.bottom);
                if (visibleBottom - visibleTop < 180) return false;

                var style = window.getComputedStyle(v);
                if (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity) === 0) {
                    return false;
                }

                var cx = Math.min(vw - 2, Math.max(2, rect.left + rect.width / 2));
                var cy = Math.min(vh - 2, Math.max(2, visibleTop + (visibleBottom - visibleTop) / 2));
                var topEl = document.elementFromPoint(cx, cy);
                if (!topEl) return false;
                if (topEl === v || v.contains(topEl)) return true;

                var parent = v.parentElement;
                for (var depth = 0; depth < 6 && parent; depth++) {
                    if (parent.contains(topEl)) {
                        var innerVideos = parent.querySelectorAll('video');
                        if (innerVideos.length === 1) return true;
                    }
                    parent = parent.parentElement;
                }
                return false;
            }

            function findForegroundPlayingVideo() {
                var videos = document.querySelectorAll('video');
                var vh = window.innerHeight || document.documentElement.clientHeight;
                var best = null;
                var bestScore = 0;
                for (var i = 0; i < videos.length; i++) {
                    var v = videos[i];
                    if (!isVideoActuallyVisible(v)) continue;
                    var rect = v.getBoundingClientRect();
                    var visibleTop = Math.max(0, rect.top);
                    var visibleBottom = Math.min(vh, rect.bottom);
                    var visibleHeight = Math.max(0, visibleBottom - visibleTop);
                    if (visibleHeight > bestScore) {
                        bestScore = visibleHeight;
                        best = v;
                    }
                }
                return best;
            }

            setInterval(function() {
                if (window.location.pathname !== lastPath) {
                    lastPath = window.location.pathname;
                    activeVideo = null;
                }

                window.__scanFeedScripts();
                drainResourceEntries();

                if (!window.__webTabVisible) return;

                var visibleVideo = findForegroundPlayingVideo();
                if (!visibleVideo) return;

                if (visibleVideo !== activeVideo) {
                    activeVideo = visibleVideo;
                    activeStartTime = Date.now();
                    visibleVideo.__unmuteBtnChecked = false;
                }

                ensureUnmutedIfForeground(visibleVideo);

                // Only mark a Reel as "seen" if the user actively touched/scrolled the feed and watched 2.5s+
                if (window.__userInteracted && visibleVideo.currentTime >= 2.5) {
                    var directSrc = visibleVideo.currentSrc || visibleVideo.src || '';
                    if (directSrc.indexOf('http') === 0) {
                        markUrlAsSeen(directSrc);
                    }

                    var now = Date.now();
                    var windowStart = Math.max(activeStartTime - 1500, now - 3500);
                    for (var i = recentResourceChunks.length - 1; i >= 0; i--) {
                        var item = recentResourceChunks[i];
                        if (item.time >= windowStart) {
                            markUrlAsSeen(item.url);
                        } else {
                            break;
                        }
                    }
                }
            }, 350);
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_web, container, false)
        progressBar = view.findViewById(R.id.web_progress)
        webView = view.findViewById(R.id.instagram_webview)

        webView?.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        // Track genuine user touch/scroll so initial auto-playing items aren't deleted before user interacts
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
            webView?.evaluateJavascript(
                "if (window.__resetCapturedHistory) window.__resetCapturedHistory();",
                null
            )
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
                val isVisible = !isHidden
                view?.evaluateJavascript(passiveObserverScript, null)
                view?.evaluateJavascript(
                    "window.__batchPreloadActive = $isBatch; window.__webTabVisible = $isVisible; if (window.__scanFeedScripts) window.__scanFeedScripts();",
                    null
                )
                CookieManager.getInstance().flush()

                // Automatically capture the user's feed on app launch without needing to watch any Reel
                val current = url ?: ""
                if (!initialFeedSyncStarted && current.contains("instagram.com") && !current.contains("/accounts/login")) {
                    initialFeedSyncStarted = true
                    autoScrollFeedSilently()
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val targetUrl = request?.url?.toString() ?: return false
                return !(targetUrl.startsWith("http://") || targetUrl.startsWith("https://"))
            }
        }

        if (savedInstanceState == null) {
            webView?.loadUrl("https://www.instagram.com/")
        }

        return view
    }

    private fun autoScrollFeedSilently() {
        val wv = webView ?: return
        // Trigger one quiet background feed pagination 3.5s after Home loads to fetch additional feed Reels
        batchPollHandler.postDelayed({
            if (isAdded && webView != null) {
                wv.evaluateJavascript(
                    """
                    (function() {
                        if (window.__scanFeedScripts) window.__scanFeedScripts();
                        if (!window.__userInteracted) {
                            window.scrollBy(0, 900);
                            setTimeout(function() {
                                if (!window.__userInteracted) window.scrollTo(0, 0);
                            }, 800);
                        }
                    })();
                    """.trimIndent(),
                    null
                )
            }
        }, 3500L)
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        val wv = webView ?: return
        wv.onResume()
        wv.resumeTimers()
        val isVisible = !hidden
        wv.evaluateJavascript("window.__webTabVisible = $isVisible;", null)

        if (!hidden) {
            wv.evaluateJavascript(
                """
                (function() {
                    var videos = document.querySelectorAll('video');
                    var vh = window.innerHeight || document.documentElement.clientHeight;
                    for (var i = 0; i < videos.length; i++) {
                        var v = videos[i];
                        var r = v.getBoundingClientRect();
                        if (r.height > 150 && r.bottom > 150 && r.top < vh - 150) {
                            v.muted = false;
                            v.volume = 1.0;
                            v.__unmuteBtnChecked = false;
                            if (v.paused) {
                                v.play().catch(function() {});
                            }
                            break;
                        }
                    }
                })();
                """.trimIndent(),
                null
            )
        }
    }

    fun startAutoPreload10() {
        val wv = webView ?: return
        batchPollHandler.removeCallbacks(batchPollRunnable)
        batchNudgeCount = 0

        wv.onResume()
        wv.resumeTimers()
        wv.evaluateJavascript(
            "window.__batchPreloadActive = true; window.__lastMediaCaptureTime = Date.now(); if (window.__scanFeedScripts) window.__scanFeedScripts();",
            null
        )

        val currentUrl = wv.url ?: ""
        if (!currentUrl.contains("/reels")) {
            wv.loadUrl("https://www.instagram.com/reels/")
            batchPollHandler.postDelayed(batchPollRunnable, 3200L)
        } else {
            batchPollHandler.postDelayed(batchPollRunnable, 1800L)
        }
    }

    fun stopAutoPreload() {
        batchNudgeCount = 0
        batchPollHandler.removeCallbacks(batchPollRunnable)
        val isVisible = !isHidden
        webView?.evaluateJavascript(
            """
            (function() {
                window.__batchPreloadActive = false;
                window.__webTabVisible = $isVisible;
                if ($isVisible) {
                    var videos = document.querySelectorAll('video');
                    var vh = window.innerHeight || document.documentElement.clientHeight;
                    for (var i = 0; i < videos.length; i++) {
                        var v = videos[i];
                        var r = v.getBoundingClientRect();
                        if (r.height > 150 && r.bottom > 150 && r.top < vh - 150) {
                            v.muted = false;
                            v.volume = 1.0;
                            v.__unmuteBtnChecked = false;
                            if (v.paused) v.play().catch(function() {});
                            break;
                        }
                    }
                }
            })();
            """.trimIndent(),
            null
        )
    }

    fun canGoBack(): Boolean = webView?.canGoBack() == true

    fun goBack() {
        webView?.goBack()
    }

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
            val ctx = context ?: return
            ReelCacheManager.enqueueDownload(ctx, url, defaultUserAgent)
        }

        @JavascriptInterface
        fun onSeenVideoUrl(url: String) {
            val ctx = context ?: return
            ReelCacheManager.markAsSeenAndDelete(ctx, url)
        }
    }
}
   
