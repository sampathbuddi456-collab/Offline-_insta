package com.local.reelcache

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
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

    private val passiveObserverScript = """
        (function() {
            if (window.__reelObserverInstalled) return;
            window.__reelObserverInstalled = true;

            var sentBaseKeys = {};
            var bufferedUrls = [];
            var activeVideo = null;
            var currentUnlocked = false;

            function captureUrl(url) {
                if (!url || typeof url !== 'string') return;
                if (url.indexOf('http') !== 0) return;
                if (url.indexOf('.mp4') === -1 && url.indexOf('cdninstagram') === -1 && url.indexOf('fbcdn') === -1) return;
                var baseKey = url.split('?')[0];
                if (sentBaseKeys[baseKey]) return;

                if (currentUnlocked) {
                    sentBaseKeys[baseKey] = true;
                    try { window.ReelBridge.onVideoUrl(url); } catch (e) {}
                } else {
                    bufferedUrls.push({ baseKey: baseKey, url: url });
                    if (bufferedUrls.length > 16) {
                        bufferedUrls.shift();
                    }
                }
            }

            function flushBuffered() {
                currentUnlocked = true;
                while (bufferedUrls.length > 0) {
                    var item = bufferedUrls.shift();
                    if (!sentBaseKeys[item.baseKey]) {
                        sentBaseKeys[item.baseKey] = true;
                        try { window.ReelBridge.onVideoUrl(item.url); } catch (e) {}
                    }
                }
            }

            if (typeof PerformanceObserver !== 'undefined') {
                try {
                    var observer = new PerformanceObserver(function(list) {
                        var entries = list.getEntries();
                        for (var i = 0; i < entries.length; i++) {
                            captureUrl(entries[i].name);
                        }
                    });
                    observer.observe({ entryTypes: ['resource'] });
                } catch (e) {}
            }

            document.addEventListener('play', function(e) {
                var v = e.target;
                if (v && v.tagName === 'VIDEO') {
                    if (activeVideo !== v) {
                        activeVideo = v;
                        currentUnlocked = false;
                        // Keep only the 6 most recent buffered URLs for this newly started video
                        if (bufferedUrls.length > 6) {
                            bufferedUrls = bufferedUrls.slice(bufferedUrls.length - 6);
                        }
                    }
                    captureUrl(v.currentSrc || v.src);
                }
            }, true);

            setInterval(function() {
                if (activeVideo && !activeVideo.paused && !currentUnlocked) {
                    if (activeVideo.currentTime >= 2.0) {
                        flushBuffered();
                    }
                }
            }, 400);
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
                view?.evaluateJavascript(passiveObserverScript, null)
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

    fun canGoBack(): Boolean = webView?.canGoBack() == true

    fun goBack() {
        webView?.goBack()
    }

    override fun onDestroyView() {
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
