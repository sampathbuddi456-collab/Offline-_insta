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
    private var activeUserAgent: String = ""

    private val hookScript = """
        (function() {
            if (window.__reelHookInstalled) return;
            window.__reelHookInstalled = true;

            function extractMp4Urls(text) {
                if (!text || text.indexOf('.mp4') === -1) return;
                var regex = /https?:\\\/\\\/[^"'\s]+\.mp4[^"'\s]*/g;
                var matches = text.match(regex);
                if (!matches) {
                    regex = /https?:\/\/[^"'\s]+\.mp4[^"'\s]*/g;
                    matches = text.match(regex);
                }
                if (matches) {
                    var seen = {};
                    for (var i = 0; i < matches.length; i++) {
                        var clean = matches[i]
                            .replace(/\\\//g, '/')
                            .replace(/\\u0026/g, '&');
                        if (clean.indexOf('bytestart=') === -1 && !seen[clean]) {
                            seen[clean] = true;
                            window.ReelBridge.onVideoUrl(clean);
                        }
                    }
                }
            }

            var origFetch = window.fetch;
            if (origFetch) {
                window.fetch = function() {
                    return origFetch.apply(this, arguments).then(function(response) {
                        try {
                            var clone = response.clone();
                            clone.text().then(extractMp4Urls).catch(function() {});
                        } catch (e) {}
                        return response;
                    });
                };
            }

            var origOpen = XMLHttpRequest.prototype.open;
            var origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url) {
                this.__reqUrl = url;
                return origOpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function() {
                this.addEventListener('load', function() {
                    try {
                        if (this.responseType === '' || this.responseType === 'text') {
                            extractMp4Urls(this.responseText);
                        }
                    } catch (e) {}
                });
                return origSend.apply(this, arguments);
            };

            document.addEventListener('play', function(e) {
                var v = e.target;
                if (v && v.tagName === 'VIDEO') {
                    var src = v.currentSrc || v.src;
                    if (src && src.indexOf('http') === 0) {
                        window.ReelBridge.onVideoUrl(src);
                    }
                }
            }, true);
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
            userAgentString = userAgentString.replace("; wv", "")
            activeUserAgent = userAgentString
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
                view?.evaluateJavascript(hookScript, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(hookScript, null)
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
            ReelCacheManager.enqueueDownload(ctx, url, activeUserAgent)
        }
    }
}
