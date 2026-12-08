package com.local.reelcache

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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

    private val autoScrollHandler = Handler(Looper.getMainLooper())
    private var autoScrollStepsLeft = 0

    private val autoScrollRunnable = object : Runnable {
        override fun run() {
            val wv = webView ?: return
            if (ReelCacheManager.getBatchRemaining() <= 0 || autoScrollStepsLeft <= 0) {
                stopAutoPreload()
                return
            }
            autoScrollStepsLeft--
            advanceToNextReel(wv)
            autoScrollHandler.postDelayed(this, 3600L)
        }
    }

    private val passiveObserverScript = """
        (function() {
            if (window.__reelObserverInstalled) return;
            window.__reelObserverInstalled = true;

            var sentBaseKeys = {};
            var candidateUrls = [];
            var activeVideo = null;
            var activeStartTime = 0;
            var currentUnlocked = false;
            var lastPath = window.location.pathname;

            function isMediaUrl(url) {
                if (!url || typeof url !== 'string') return false;
                if (url.indexOf('http') !== 0) return false;
                return url.indexOf('.mp4') !== -1 ||
                       url.indexOf('cdninstagram') !== -1 ||
                       url.indexOf('fbcdn') !== -1;
            }

            function sendUrl(url) {
                if (!isMediaUrl(url)) return;
                var baseKey = url.split('?')[0];
                if (sentBaseKeys[baseKey]) return;
                sentBaseKeys[baseKey] = true;
                try {
                    window.ReelBridge.onVideoUrl(url);
                } catch (e) {}
            }

            function recordCandidate(url) {
                if (!isMediaUrl(url)) return;
                var baseKey = url.split('?')[0];
                if (sentBaseKeys[baseKey]) return;

                if (currentUnlocked && !window.__batchPreloadActive) return;

                var now = Date.now();
                for (var i = 0; i < candidateUrls.length; i++) {
                    if (candidateUrls[i].baseKey === baseKey) {
                        candidateUrls[i].url = url;
                        candidateUrls[i].time = now;
                        return;
                    }
                }
                candidateUrls.push({ baseKey: baseKey, url: url, time: now });
                if (candidateUrls.length > 30) {
                    candidateUrls.shift();
                }
            }

            function drainResourceEntries() {
                try {
                    var entries = performance.getEntriesByType('resource');
                    for (var i = 0; i < entries.length; i++) {
                        recordCandidate(entries[i].name);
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
                            recordCandidate(entries[i].name);
                        }
                        if (performance.clearResourceTimings) {
                            performance.clearResourceTimings();
                        }
                    });
                    observer.observe({ entryTypes: ['resource'] });
                } catch (e) {}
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

            function findTargetVideo() {
                var videos = document.querySelectorAll('video');
                if (videos.length === 0) return null;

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
                if (best) return best;

                // When WebFragment is hidden in Cache tab during 10+ batch preload, WebView layout may be 0x0
                if (window.__batchPreloadActive) {
                    for (var j = videos.length - 1; j >= 0; j--) {
                        var candidate = videos[j];
                        if (candidate.src || candidate.currentSrc || candidate.readyState >= 1) {
                            candidate.muted = true;
                            candidate.play().catch(function() {});
                            return candidate;
                        }
                    }
                }
                return null;
            }

            setInterval(function() {
                if (window.location.pathname !== lastPath) {
                    lastPath = window.location.pathname;
                    candidateUrls = [];
                    activeVideo = null;
                    currentUnlocked = false;
                }

                drainResourceEntries();
                var targetVideo = findTargetVideo();
                if (!targetVideo) return;

                if (targetVideo !== activeVideo) {
                    activeVideo = targetVideo;
                    activeStartTime = Date.now();
                    currentUnlocked = false;
                }

                var isBatch = !!window.__batchPreloadActive;
                var readyToCapture = isBatch
                    ? (targetVideo.currentTime >= 0.2 || targetVideo.readyState >= 2)
                    : (targetVideo.currentTime >= 1.2);

                if (!currentUnlocked && readyToCapture) {
                    currentUnlocked = true;

                    var directSrc = targetVideo.currentSrc || targetVideo.src || '';
                    if (directSrc.indexOf('http') === 0) {
                        sendUrl(directSrc);
                    }

                    var cutoff = activeStartTime - (isBatch ? 8000 : 5000);
                    var recent = [];
                    for (var i = 0; i < candidateUrls.length; i++) {
                        if (candidateUrls[i].time >= cutoff) {
                            recent.push(candidateUrls[i]);
                        }
                    }
                    var limit = isBatch ? 6 : 4;
                    if (recent.length > limit) {
                        recent = recent.slice(recent.length - limit);
                    }
                    for (var j = 0; j < recent.length; j++) {
                        sendUrl(recent[j].url);
                    }
                    candidateUrls = [];
                }
            }, 300);
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_web, container, false)
        progressBar = view.findViewById(R.id.web_progress)
        webView = view.findViewById(R.id.instagram_webview)

        webView?.setLayerType(View.LAYER_TYPE_HARDWARE, null)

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
                view?.evaluateJavascript(passiveObserverScript, null)
                view?.evaluateJavascript("window.__batchPreloadActive = $isBatch;", null)
                CookieManager.getInstance().flush()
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

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        val wv = webView ?: return
        wv.onResume()
        wv.resumeTimers()
        if (!hidden) {
            // Auto-resume the foreground video when switching back from Saved Reels
            wv.evaluateJavascript(
                """
                (function() {
                    var videos = document.querySelectorAll('video');
                    var vh = window.innerHeight || document.documentElement.clientHeight;
                    for (var i = 0; i < videos.length; i++) {
                        var v = videos[i];
                        var r = v.getBoundingClientRect();
                        if (r.height > 150 && r.bottom > 150 && r.top < vh - 150) {
                            v.play().catch(function() {});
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
        autoScrollHandler.removeCallbacks(autoScrollRunnable)
        autoScrollStepsLeft = 15

        wv.onResume()
        wv.resumeTimers()
        wv.evaluateJavascript("window.__batchPreloadActive = true;", null)

        val currentUrl = wv.url ?: ""
        if (!currentUrl.contains("/reels")) {
            wv.loadUrl("https://www.instagram.com/reels/")
            autoScrollHandler.postDelayed(autoScrollRunnable, 4200L)
        } else {
            autoScrollHandler.postDelayed(autoScrollRunnable, 1200L)
        }
    }

    fun stopAutoPreload() {
        autoScrollStepsLeft = 0
        autoScrollHandler.removeCallbacks(autoScrollRunnable)
        webView?.evaluateJavascript("window.__batchPreloadActive = false;", null)
    }

    private fun advanceToNextReel(wv: WebView) {
        wv.onResume()
        wv.resumeTimers()

        // 1. JS wheel + ArrowDown advances Instagram Reels even while WebView is hidden in Cache tab
        wv.evaluateJavascript(
            """
            (function() {
                window.__batchPreloadActive = true;
                var target = document.elementFromPoint((window.innerWidth || 360) / 2, (window.innerHeight || 640) / 2) || document.body;
                target.dispatchEvent(new WheelEvent('wheel', { deltaY: 700, bubbles: true, cancelable: true }));
                document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', keyCode: 40, which: 40, bubbles: true }));
                window.scrollBy(0, window.innerHeight || 640);
            })();
            """.trimIndent(),
            null
        )

        // 2. Also dispatch a vertical swipe gesture when WebView is laid out
        val width = wv.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = wv.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val x = width * 0.5f
        val startY = height * 0.78f
        val endY = height * 0.22f
        val downTime = SystemClock.uptimeMillis()

        wv.dispatchTouchEvent(MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, startY, 0))
        val steps = 8
        for (i in 1..steps) {
            val t = downTime + (i * 20L)
            val y = startY + ((endY - startY) * (i.toFloat() / steps))
            wv.dispatchTouchEvent(MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, x, y, 0))
        }
        val upTime = downTime + ((steps + 1) * 20L)
        wv.dispatchTouchEvent(MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, endY, 0))
    }

    fun canGoBack(): Boolean = webView?.canGoBack() == true

    fun goBack() {
        webView?.goBack()
    }

    override fun onDestroyView() {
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
    }
}
