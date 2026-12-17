function isStoryEndpoint(url) {
    var u = (url || '').toLowerCase();
    return window.location.pathname.indexOf('/stories/') !== -1 ||
           u.indexOf('reels_media') !== -1 ||
           u.indexOf('reels_tray') !== -1 ||
           u.indexOf('/story/') !== -1;
}

function extractUrlsFromText(text, sourceUrl) {
    if (!text || typeof text !== 'string') return;
    if (text.indexOf('cdninstagram') === -1 && text.indexOf('fbcdn') === -1) return;

    var pathMatch = window.location.pathname.match(/^\/stories\/([^\/]+)/);
    var defaultOwner = pathMatch ? pathMatch[1] : (window.__ghostStoryOwner || 'story');

    // ONLY parse as Stories if the response actually came from a Story endpoint or /stories/ page
    if (isStoryEndpoint(sourceUrl) &&
        (text.indexOf('reels_media') !== -1 || text.indexOf('video_versions') !== -1 || text.indexOf('image_versions2') !== -1)) {
        var cleanedText = text.replace(/^for\s*\(\s*;\s*;\s*\)\s*;?\s*/, '');
        var lines = cleanedText.split('\n');
        for (var l = 0; l < lines.length; l++) {
            var line = lines[l].trim();
            if (line.length < 10) continue;
            try { findStoryItemsDeep(JSON.parse(line), defaultOwner, 0, []); } catch (e) {}
        }
        return;
    }

    // Everything else (Home feed / Reels feed) goes to the Reels tab
    var matches = text.match(/https?:\\\/\\\/[^"'\s<>]+\.mp4[^"'\s<>]*|https?:\/\/[^"'\s<>]+\.mp4[^"'\s<>]*/g);
    if (matches) {
        for (var i = 0; i < matches.length; i++) queueFeedMediaUrl(matches[i]);
    }
}
// inside window.fetch:
response.clone().text().then(function(t) { extractUrlsFromText(t, reqUrl); }).catch(function() {});

// inside XMLHttpRequest load listener:
if (typeof this.responseText === 'string') extractUrlsFromText(this.responseText, this.__reqUrl);                                                                                                  
