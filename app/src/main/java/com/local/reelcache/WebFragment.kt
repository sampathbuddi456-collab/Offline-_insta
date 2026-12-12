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
                    if (!window.__lastMediaCaptureTime || (now - window.__lastMediaCaptureTime) > 2600) {
                        var vh = Math.max(window.innerHeight || 0, 640);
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
                            if (!advanced) {
                                window.scrollBy(0, vh);
                            }
                            try {
                                document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', keyCode: 40, which: 40, bubbles: true }));
                            } catch (e) {}
                        }
                        window.__lastMediaCaptureTime = now;
                    }
                                        if (!window.__webTabVisible) {
                        var allVids = document.querySelectorAll('video');
                        for (var k = 0; k < allVids.length; k++) {
                            allVids[k].muted = true;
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
            var sentStoryBaseKeys = {};
            var activeVideo = null;
            var lastPath = window.location.pathname;
            window.__webTabVisible = true;
            window.__batchPreloadActive = false;
            window.__lastMediaCaptureTime = 0;
            window.__userInteracted = false;
            window.__trayItemsByUser = {};
            window.__ghostStoryOwner = '';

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

            function isStorySeenRequest(url, bodyText) {
                var u = (url || '').toLowerCase();
                var b = (bodyText || '').toLowerCase();
                if (u.indexOf('/stories/reel/seen') !== -1 || u.indexOf('reel/seen') !== -1) return true;
                if (u.indexOf('graphql') !== -1 && (b.indexOf('seenmutation') !== -1 || b.indexOf('viewseenat') !== -1)) {
                    return true;
                }
                return false;
            }

            function getCsrfToken() {
                var m = document.cookie.match(/csrftoken=([^;]+)/);
                return m ? m[1] : '';
            }

            function igHeaders() {
                return {
                    'x-ig-app-id': '936619743392459',
                    'x-csrftoken': getCsrfToken(),
                    'x-requested-with': 'XMLHttpRequest',
                    'accept': '*/*'
                };
            }

            function emitStoryMedia(url, isImage, owner) {
                var clean = normalizeUrl(url);
                if (!clean || clean.indexOf('http') !== 0) return false;
                var baseKey = clean.split('?')[0];
                if (sentStoryBaseKeys[baseKey]) return false;
                sentStoryBaseKeys[baseKey] = true;
                try {
                    window.ReelBridge.onStoryMediaUrl(clean, isImage, owner || 'story');
                    return true;
                } catch (e) {
                    return false;
                }
            }
                        function processStoryItems(items, ownerName) {
                var count = 0;
                if (!items || !items.length) return 0;
                for (var i = 0; i < items.length; i++) {
                    var item = items[i];
                    if (!item) continue;
                    var user = (item.user && item.user.username) ? item.user.username : (ownerName || 'story');
                    if (item.video_versions && item.video_versions.length > 0) {
                        if (emitStoryMedia(item.video_versions[0].url, false, user)) count++;
                    } else if (item.image_versions2 && item.image_versions2.candidates && item.image_versions2.candidates.length > 0) {
                        if (emitStoryMedia(item.image_versions2.candidates[0].url, true, user)) count++;
                    }
                }
                return count;
            }

            function findStoryItemsDeep(node, fallbackOwner, depth, visited) {
                if (!node || typeof node !== 'object' || depth > 14) return 0;
                if (visited.indexOf(node) !== -1) return 0;
                visited.push(node);

                var currentOwner = fallbackOwner;
                if (node.user && typeof node.user.username === 'string' && node.user.username.length > 0) {
                    currentOwner = node.user.username;
                }

                var total = 0;
                if (Array.isArray(node.items) && node.items.length > 0) {
                    var sample = node.items[0];
                    if (sample && (sample.video_versions || sample.image_versions2)) {
                        total += processStoryItems(node.items, currentOwner);
                        return total;
                    }
                }

                if ((node.video_versions || node.image_versions2) && (node.taken_at || node.expiring_at || node.media_type)) {
                    total += processStoryItems([node], currentOwner);
                    return total;
                }

                if (Array.isArray(node)) {
                    for (var i = 0; i < node.length; i++) {
                        total += findStoryItemsDeep(node[i], currentOwner, depth + 1, visited);
                    }
                } else {
                    var keys = Object.keys(node);
                    for (var k = 0; k < keys.length; k++) {
                        var key = keys[k];
                        if (key === 'extensions' || key === 'page_info') continue;
                        total += findStoryItemsDeep(node[key], currentOwner, depth + 1, visited);
                    }
                }
                return total;
            }

            window.__runGhostStoryStep = function(ownerHint) {
                var owner = ownerHint || window.__ghostStoryOwner || 'story';
                try {
                    var buttons = document.querySelectorAll('button, [role="button"]');
                    for (var i = 0; i < buttons.length; i++) {
                        var txt = (buttons[i].innerText || buttons[i].textContent || '').trim().toLowerCase();
                        if (txt === 'view story' || txt === 'continue' || txt === 'watch story') {
                            buttons[i].click();
                            break;
                        }
                    }
                } catch (e) {}

                try {
                    var vids = document.querySelectorAll('video');
                    for (var v = 0; v < vids.length; v++) {
                        vids[v].muted = true;
                        var src = vids[v].currentSrc || vids[v].src || '';
                        if (src.indexOf('http') === 0) {
                            emitStoryMedia(src, false, owner);
                        }
                    }
                    var imgs = document.querySelectorAll('img');
                    for (var m = 0; m < imgs.length; m++) {
                        var img = imgs[m];
                        var iSrc = img.currentSrc || img.src || '';
                        if (iSrc.indexOf('http') === 0 &&
                            (iSrc.indexOf('cdninstagram') !== -1 || iSrc.indexOf('fbcdn') !== -1) &&
                            (img.naturalWidth >= 400 || img.clientHeight >= 300) &&
                            iSrc.indexOf('s150x150') === -1 && iSrc.indexOf('s320x320') === -1) {
                            emitStoryMedia(iSrc, true, owner);
                        }
                    }
                } catch (e2) {}

                try {
                    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', code: 'ArrowRight', keyCode: 39, which: 39, bubbles: true }));
                } catch (e3) {}
            };
                     window.__loadStoryTrayUsers = async function() {
                try {
                    var trayRes = await fetch('https://www.instagram.com/api/v1/feed/reels_tray/', {
                        headers: igHeaders(),
                        credentials: 'include'
                    });
                    var trayJson = await trayRes.json();
                    var trayList = (trayJson && trayJson.tray) ? trayJson.tray : [];
                    var users = [];
                    var seenIds = {};
                    window.__trayItemsByUser = {};
                    for (var i = 0; i < trayList.length; i++) {
                        var item = trayList[i];
                        if (!item) continue;
                        var uObj = item.user || {};
                        var rawId = uObj.pk != null ? String(uObj.pk) : (item.id != null ? String(item.id) : '');
                        var uname = uObj.username || '';
                        var fname = uObj.full_name || '';
                        if (!rawId || rawId.indexOf('highlight:') === 0 || !uname || seenIds[rawId]) continue;
                        seenIds[rawId] = true;
                        if (Array.isArray(item.items) && item.items.length > 0) {
                            window.__trayItemsByUser[uname] = item.items;
                        }
                        var hasUnseen = (item.latest_reel_media || 0) > (item.seen || 0);
                        users.push({ id: rawId, username: uname, fullName: fname, hasUnseen: hasUnseen });
                    }
                    window.ReelBridge.onStoryTrayUsers(JSON.stringify(users));
                } catch (e) {
                    window.ReelBridge.onStoryTrayUsers('[]');
                }
            };

            window.__fetchStoriesAnonymously = async function(targetUsername, targetUserId) {
                try {
                    var cleanUser = (targetUsername || '').replace(/^@+/, '').trim();
                    var userId = (targetUserId || '').trim();
                    var label = cleanUser.length > 0 ? ('@' + cleanUser) : userId;

                    window.ReelBridge.onStoryStatus('Fetching stories for ' + label + '...');
                    var saved = 0;

                    if (cleanUser && window.__trayItemsByUser && window.__trayItemsByUser[cleanUser]) {
                        saved += processStoryItems(window.__trayItemsByUser[cleanUser], cleanUser);
                    }

                    if (!userId && cleanUser.length > 0) {
                        try {
                            var profRes = await fetch('https://www.instagram.com/api/v1/users/web_profile_info/?username=' + encodeURIComponent(cleanUser), {
                                headers: igHeaders(),
                                credentials: 'include'
                            });
                            if (profRes.ok) {
                                var profJson = await profRes.json();
                                userId = (profJson && profJson.data && profJson.data.user && profJson.data.user.id) ? String(profJson.data.user.id) : '';
                            }
                        } catch (e0) {}
                    }

                    if (saved === 0 && userId) {
                        try {
                            var mediaRes = await fetch('https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=' + encodeURIComponent(userId), {
                                headers: igHeaders(),
                                credentials: 'include'
                            });
                            if (mediaRes.ok) {
                                var mediaJson = await mediaRes.json();
                                saved += findStoryItemsDeep(mediaJson, cleanUser || label, 0, []);
                            }
                        } catch (e1) {}
                    }

                    if (saved === 0 && userId) {
                        try {
                            var userStoryRes = await fetch('https://www.instagram.com/api/v1/feed/user/' + encodeURIComponent(userId) + '/story/', {
                                headers: igHeaders(),
                                credentials: 'include'
                            });
                            if (userStoryRes.ok) {
                                var userStoryJson = await userStoryRes.json();
                                saved += findStoryItemsDeep(userStoryJson, cleanUser || label, 0, []);
                            }
                        } catch (e2) {}
                    }

                    if (saved > 0) {
                        window.ReelBridge.onStoryStatus('Downloading ' + saved + ' stories from ' + label + ' silently');
                    } else if (cleanUser.length > 0) {
                        window.ReelBridge.onStoryStatus('Opening ' + label + ' in Ghost Mode...');
                        window.ReelBridge.onFallbackGhostStory(cleanUser);
                    } else {
                        window.ReelBridge.onStoryStatus('No active stories found for ' + label);
                    }
                } catch (err) {
                    window.ReelBridge.onStoryStatus('Story fetch error: verify login in Instagram tab');
                }
            };
                        function queueFeedMediaUrl(rawUrl) {
                var clean = normalizeUrl(rawUrl);
                if (!isMediaUrl(clean)) return;
                var baseKey = clean.split('?')[0];
                if (window.location.pathname.indexOf('/stories/') !== -1) {
                    emitStoryMedia(clean, false, window.__ghostStoryOwner || 'story');
                    return;
                }
                if (seenBaseKeys[baseKey] || sentFeedBaseKeys[baseKey]) return;
                sentFeedBaseKeys[baseKey] = true;
                window.__lastMediaCaptureTime = Date.now();
                try {
                    window.ReelBridge.onVideoUrl(clean);
                } catch (e) {}
            }

            function markDirectUrlAsSeen(rawUrl) {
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

                if (text.indexOf('reels_media') !== -1 || text.indexOf('xdt_api__v1__feed__reels_media') !== -1 || text.indexOf('video_versions') !== -1 || text.indexOf('image_versions2') !== -1) {
                    try {
                        var parsed = JSON.parse(text);
                        var pathMatch = window.location.pathname.match(/^\/stories\/([^\/]+)/);
                        var defaultOwner = pathMatch ? pathMatch[1] : (window.__ghostStoryOwner || 'story');
                        findStoryItemsDeep(parsed, defaultOwner, 0, []);
                    } catch (e) {}
                }

                var matches = text.match(/https?:\\\/\\\/[^"'\s<>]+\.mp4[^"'\s<>]*|https?:\/\/[^"'\s<>]+\.mp4[^"'\s<>]*/g);
                if (!matches) return;
                for (var i = 0; i < matches.length; i++) {
                    queueFeedMediaUrl(matches[i]);
                }
            }

            window.__scanFeedScripts = function() {
                try {
                    var scripts = document.querySelectorAll('script[type="application/json"], script:not([src])');
                    for (var i = 0; i < scripts.length; i++) {
                        var s = scripts[i];
                        if (s.__reelScanned) continue;
                        var content = s.textContent || '';
                        if (content.length > 200 && (content.indexOf('.mp4') !== -1 || content.indexOf('video_versions') !== -1 || content.indexOf('reels_media') !== -1)) {
                            s.__reelScanned = true;
                            extractUrlsFromText(content);
                        }
                    }
                } catch (e) {}
            };

            window.__scanFeedScripts();

            try {
                var domObserver = new MutationObserver(function() {
                    window.__scanFeedScripts();
                });
                if (document.documentElement) {
                    domObserver.observe(document.documentElement, { childList: true, subtree: true });
                }
            } catch (e) {}

            if (window.fetch) {
                var origFetch = window.fetch;
                window.fetch = function() {
                    var reqUrl = typeof arguments[0] === 'string' ? arguments[0] : (arguments[0] && arguments[0].url);
                    var opts = arguments[1] || {};
                    var bodyStr = typeof opts.body === 'string' ? opts.body : '';
                    if (isStorySeenRequest(reqUrl, bodyStr)) {
                        return Promise.resolve(new Response('{"status":"ok"}', {
                            status: 200,
                            headers: { 'Content-Type': 'application/json' }
                        }));
                    }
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
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                    this.__reqUrl = url;
                    return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function(body) {
                    var bodyStr = typeof body === 'string' ? body : '';
                    if (isStorySeenRequest(this.__reqUrl, bodyStr)) {
                        try {
                            Object.defineProperty(this, 'status', { value: 200 });
                            Object.defineProperty(this, 'readyState', { value: 4 });
                            Object.defineProperty(this, 'responseText', { value: '{"status":"ok"}' });
                        } catch (e) {}
                        return;
                    }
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

            function drainResourceEntries() {
                try {
                    var entries = performance.getEntriesByType('resource');
                    for (var i = 0; i < entries.length; i++) {
                        queueFeedMediaUrl(entries[i].name);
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
                            queueFeedMediaUrl(entries[i].name);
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
                    visibleVideo.__unmuteBtnChecked = false;
                }

                ensureUnmutedIfForeground(visibleVideo);

                if (window.location.pathname.indexOf('/stories/') === -1 &&
                    window.__userInteracted &&
                    visibleVideo.currentTime >= 3.0) {
                    var directSrc = visibleVideo.currentSrc || visibleVideo.src || '';
                    if (directSrc.indexOf('http') === 0) {
                        markDirectUrlAsSeen(directSrc);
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

    fun loadStoryTrayUsers() {
        val wv = webView ?: return
        wv.onResume()
        wv.resumeTimers()
        wv.evaluateJavascript(
            """
            (function() {
                if (window.__loadStoryTrayUsers) {
                    window.__loadStoryTrayUsers();
                } else {
                    window.ReelBridge.onStoryTrayUsers('[]');
                }
            })();
            """.trimIndent(),
            null
        )
    }

    fun fetchStoriesAnonymously(username: String, userId: String = "") {
        val wv = webView ?: return
        wv.onResume()
        wv.resumeTimers()
        val escapedUser = username.replace("\\", "\\\\").replace("'", "\\'")
        val escapedId = userId.replace("\\", "\\\\").replace("'", "\\'")
        wv.evaluateJavascript(
            """
            (function() {
                if (window.__fetchStoriesAnonymously) {
                    window.__fetchStoriesAnonymously('$escapedUser', '$escapedId');
                }
            })();
            """.trimIndent(),
            null
        )
    }

    private fun loadGhostStoryInBackground(username: String) {
        val wv = webView ?: return
        wv.onResume()
        wv.resumeTimers()
        val clean = username.replace(Regex("[^a-zA-Z0-9._]"), "")
        if (clean.isEmpty()) return

        wv.evaluateJavascript("window.__ghostStoryOwner = '$clean';", null)
        wv.loadUrl("https://www.instagram.com/stories/$clean/")

        for (step in 1..6) {
            val delayMs = step * 1400L
            batchPollHandler.postDelayed({
                if (isAdded && webView != null) {
                    webView?.onResume()
                    webView?.resumeTimers()
                    webView?.evaluateJavascript(
                        "if (window.__runGhostStoryStep) window.__runGhostStoryStep('$clean');",
                        null
                    )
                }
            }, delayMs)
        }

        batchPollHandler.postDelayed({
            if (isAdded && webView != null) {
                ReelCacheManager.notifyStoryStatus("Ghost Mode finished for @$clean — tap Refresh")
                if (webView?.url?.contains("/stories/") == true) {
                    webView?.loadUrl("https://www.instagram.com/")
                }
            }
        }, 9200L)
    }

    private fun autoScrollFeedSilently() {
        val wv = webView ?: return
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

        @JavascriptInterface
        fun onStoryMediaUrl(url: String, isImage: Boolean, username: String) {
            val ctx = context ?: return
            ReelCacheManager.enqueueStoryDownload(ctx, url, defaultUserAgent, isImage, username)
        }

        @JavascriptInterface
        fun onStoryStatus(message: String) {
            ReelCacheManager.notifyStoryStatus(message)
        }

        @JavascriptInterface
        fun onStoryTrayUsers(jsonArrayString: String) {
            ReelCacheManager.notifyStoryTrayUsers(jsonArrayString)
        }

        @JavascriptInterface
        fun onFallbackGhostStory(username: String) {
            batchPollHandler.post {
                loadGhostStoryInBackground(username)
            }
        }
    }
}
