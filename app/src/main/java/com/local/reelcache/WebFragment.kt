package com.local.reelcache

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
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
            window.__batchTargetVideo = null;
            window.__webTabVisible = true;

            function isMediaUrl(url) {
                if (!url || typeof url !== 'string') return false;
                if (url.indexOf('http') !== 0) return false;
                if (url.indexOf('.jpg') !== -1 || url.indexOf('.webp') !== -1 || url.indexOf('.png') !== -1) return false;
                return url.indexOf('.mp4') !== -1 ||
                       (url.indexOf('cdninstagram') !== -1 && url.indexOf('video') !== -1) ||
                       (url.indexOf('fbcdn') !== -1 && url.indexOf('video') !== -1);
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

                var now = Date.now();
                if (currentUnlocked && (now - activeStartTime) <= 6500) {
                    sendUrl(url);
                    return;
                }

                for (var i = 0; i < candidateUrls.length; i++) {
                    if (candidateUrls[i].baseKey === baseKey) {
                        candidateUrls[i].url = url;
                        candidateUrls[i].time = now;
                        return;
                    }
                }
                candidateUrls.push({ baseKey: baseKey, url: url, time: now });
                if (candidateUrls.length > 40) {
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

            function ensureUnmutedIfForeground(v) {
                if (!v || !window.__webTabVisible || window.__batchPreloadActive) return;
                try {
                    if (v.muted) v.muted = false;
                    if (v.volume < 1.0) v.volume = 1.0;
                } catch (e) {}

                // Sync Instagram's UI audio toggle if it still shows "Audio is muted"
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

            function findTargetVideo() {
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
                if (best) return best;

                // Fallback when WebFragment is hidden in Cache tab during 10+ batch preload
                if (window.__batchPreloadActive) {
                    var target = window.__batchTargetVideo;
                    if (target && document.body.contains(target)) {
                        target.muted = true;
                        if (target.paused) {
                            target.play().catch(function() {});
                        }
                        return target;
                    }
                    if (videos.length > 0) {
                        var lastVid = videos[videos.length - 1];
                        lastVid.muted = true;
                        if (lastVid.paused) {
                            lastVid.play().catch(function() {});
                        }
                        return lastVid;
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
                    targetVideo.__unmuteBtnChecked = false;
                }

                ensureUnmutedIfForeground(targetVideo);

                var isBatch = !!window.__batchPreloadActive;
                var minPlaySec = isBatch ? 0.8 : 1.2;

                if (!currentUnlocked && targetVideo.currentTime >= minPlaySec) {
                    currentUnlocked = true;

                    var directSrc = targetVideo.currentSrc || targetVideo.src || '';
                    if (directSrc.indexOf('http') === 0) {
                        sendUrl(directSrc);
                    }

                    var cutoff = activeStartTime - 6000;
                    var recent = [];
                    for (var i = 0; i < candidateUrls.length; i++) {
                        if (candidateUrls[i].time >= cutoff) {
                            recent.push(candidateUrls[i]);
                        }
                    }
                    var limit = isBatch ? 10 : 8;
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
                val isVisible = !isHidden
                view?.evaluateJavascript(passiveObserverScript, null)
                view?.evaluateJavascript(
                    "window.__batchPreloadActive = $isBatch; window.__webTabVisible = $isVisible;",
                    null
                )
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
        autoScrollHandler.removeCallbacks(autoScrollRunnable)
        autoScrollStepsLeft = 16

        wv.onResume()
        wv.resumeTimers()
        wv.evaluateJavascript("window.__batchPreloadActive = true;", null)

        val currentUrl = wv.url ?: ""
        if (!currentUrl.contains("/reels")) {
            wv.loadUrl("https://www.instagram.com/reels/")
            autoScrollHandler.postDelayed(autoScrollRunnable, 4000L)
        } else {
            advanceToNextReel(wv)
            autoScrollHandler.postDelayed(autoScrollRunnable, 3400L)
        }
    }

    fun stopAutoPreload() {
        autoScrollStepsLeft = 0
        autoScrollHandler.removeCallbacks(autoScrollRunnable)
        val isVisible = !isHidden
        webView?.evaluateJavascript(
            """
            (function() {
                window.__batchPreloadActive = false;
                window.__batchTargetVideo = null;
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

    private fun advanceToNextReel(wv: WebView) {
        wv.onResume()
        wv.resumeTimers()

        wv.evaluateJavascript(
            """
            (function() {
                window.__batchPreloadActive = true;
                var vh = window.innerHeight || 640;
                var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
                vids.sort(function(a, b) {
                    return a.getBoundingClientRect().top - b.getBoundingClientRect().top;
                });

                var currentIdx = -1;
                for (var i = 0; i < vids.length; i++) {
                    var r = vids[i].getBoundingClientRect();
                    if (r.height > 120 && r.top >= -120 && r.top < vh * 0.6) {
                        currentIdx = i;
                        break;
                    }
                }

                if (currentIdx >= 0 && currentIdx + 1 < vids.length) {
                    var prevVid = vids[currentIdx];
                    var nextVid = vids[currentIdx + 1];
                    try { prevVid.pause(); } catch (e) {}
                    nextVid.scrollIntoView({ behavior: 'auto', block: 'center' });
                    window.__batchTargetVideo = nextVid;
                    setTimeout(function() {
                        if (!window.__webTabVisible) nextVid.muted = true;
                        nextVid.play().catch(function() {});
                    }, 250);
                    return;
                }

                var scrolled = false;
                var all = document.querySelectorAll('div, main, section');
                for (var j = 0; j < all.length; j++) {
                    var el = all[j];
                    var st = window.getComputedStyle(el);
                    if ((st.overflowY === 'scroll' || st.overflowY === 'auto') &&
                        el.scrollHeight > el.clientHeight + 200 &&
                        el.clientHeight >= vh * 0.6) {
                        el.scrollBy({ top: el.clientHeight, behavior: 'auto' });
                        scrolled = true;
                        break;
                    }
                }
                if (!scrolled) {
                    window.scrollBy({ top: vh, behavior: 'auto' });
                }

                setTimeout(function() {
                    var updated = document.querySelectorAll('video');
                    for (var k = 0; k < updated.length; k++) {
                        var ur = updated[k].getBoundingClientRect();
                        if (ur.height > 120 && ur.top >= -120 && ur.top < vh * 0.6) {
                            window.__batchTargetVideo = updated[k];
                            if (!window.__webTabVisible) updated[k].muted = true;
                            updated[k].play().catch(function() {});
                            break;
                        }
                    }
                }, 400);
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
