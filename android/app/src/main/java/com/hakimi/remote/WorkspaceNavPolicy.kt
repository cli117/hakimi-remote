package com.hakimi.remote

import org.json.JSONObject

/**
 * Pure navigation and reload policy helpers for [WebWorkspaceActivity] so fast SPA
 * switching, deferred-connect loading, and white-screen recovery stay unit-testable.
 */
object WorkspaceNavPolicy {

    @Volatile
    var lastForegroundWasWorkspace: Boolean = false
        private set

    fun markWorkspaceForeground() {
        lastForegroundWasWorkspace = true
    }

    fun markConfigForeground() {
        lastForegroundWasWorkspace = false
    }

    fun clearWorkspaceIfDestroyed() {
        lastForegroundWasWorkspace = false
    }

    /**
     * Pure launch/resume routing rule for [MainActivity]:
     * - Cold launch / after killing task from Recents (`isFreshCreate == true`, or
     *   `workspaceAlive == false`): ALWAYS stay on Config page (never auto-start engine, never
     *   auto-jump into WebWorkspaceActivity) unless an explicit notification intent asked for
     *   workspace (`explicitPreferWorkspace == true`).
     * - Returning from background while user was on Config page (`lastForegroundWasWorkspace == false`):
     *   ALWAYS stay on Config page.
     * - Returning from background while user was in WebWorkspaceActivity (`workspaceAlive == true`
     *   && `lastForegroundWasWorkspace == true`) and launcher routes `ACTION_MAIN` to MainActivity:
     *   restore WebWorkspaceActivity seamlessly.
     */
    fun shouldAutoOpenWorkspaceFromMain(
        isFreshCreate: Boolean,
        explicitStayOnConfig: Boolean,
        explicitPreferWorkspace: Boolean,
        isLauncherMainReentry: Boolean,
        workspaceAlive: Boolean,
        lastForegroundWasWorkspace: Boolean,
        connectedPort: Int
    ): Boolean {
        if (explicitStayOnConfig || connectedPort <= 0) return false
        if (explicitPreferWorkspace) return true
        if (isFreshCreate) return false
        return isLauncherMainReentry && workspaceAlive && lastForegroundWasWorkspace
    }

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
