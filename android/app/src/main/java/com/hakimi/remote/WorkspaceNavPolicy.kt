package com.hakimi.remote

import org.json.JSONObject

/**
 * Pure navigation and reload policy helpers for [WebWorkspaceActivity] so fast SPA
 * switching, deferred-connect loading, and white-screen recovery stay unit-testable.
 */
object WorkspaceNavPolicy {

    fun buildTargetUrl(port: Int, cascadeId: String?): String {
        val cid = cascadeId?.trim().orEmpty()
        return if (cid.isNotEmpty()) {
            "http://127.0.0.1:$port/c/$cid"
        } else {
            "http://127.0.0.1:$port/"
        }
    }

    fun stripUrlHash(url: String?): String {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val hashIdx = raw.indexOf('#')
        return if (hashIdx >= 0) raw.substring(0, hashIdx) else raw
    }

    fun shouldLoadOnConnected(
        initialLoadDeferred: Boolean,
        wasReconnecting: Boolean,
        currentPort: Int,
        newPort: Int,
        hasCompletedCleanLoad: Boolean,
        isLoadInFlight: Boolean
    ): Boolean {
        if (newPort <= 0) return false
        return initialLoadDeferred ||
            wasReconnecting ||
            newPort != currentPort ||
            (!hasCompletedCleanLoad && !isLoadInFlight)
    }

    fun isCriticalAssetPath(path: String?): Boolean {
        val p = path?.trim().orEmpty()
        return p == "/main.js" || p == "/prism_bundle.js"
    }

    /**
     * Builds a tiny self-contained JS snippet that switches the loaded Antigravity SPA
     * to `/c/<cascadeId>` in-place (<50ms) without cold-reloading the 14MB main bundle.
     * Returns `"spa"` if client-side navigation succeeded, or `"reload"` if the caller
     * should fall back to `webView.loadUrl(...)` (e.g. blank screen, offline page, or login gate).
     */
    fun buildSpaNavigateJs(cascadeId: String): String {
        val quotedCid = JSONObject.quote(cascadeId.trim())
        return """
            (function(){
              try {
                if (!window.__HAKIMI_COMPANION_BRIDGE_READY__) return 'reload';
                var root = document.getElementById('root');
                if (!root || root.childElementCount === 0) return 'reload';
                var bodyText = (document.body && document.body.innerText) || '';
                if (bodyText.indexOf('通过 Google 继续') !== -1 || bodyText.indexOf('Continue with Google') !== -1) {
                  return 'reload';
                }
                var cid = $quotedCid;
                if (!cid) return 'reload';
                var target = '/c/' + encodeURIComponent(cid);
                if (location.pathname !== target) {
                  var isNativePush = String(history.pushState).indexOf('[native code]') !== -1;
                  history.pushState({}, '', target);
                  if (isNativePush) {
                    window.dispatchEvent(new PopStateEvent('popstate'));
                  }
                }
                return 'spa';
              } catch (e) {
                return 'reload';
              }
            })();
        """.trimIndent()
    }
}
