package com.hakimi.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceNavPolicyTest {

    @Test
    fun buildTargetUrlFormatsRootAndCascade() {
        assertEquals("http://127.0.0.1:18081/", WorkspaceNavPolicy.buildTargetUrl(18081, ""))
        assertEquals("http://127.0.0.1:18081/", WorkspaceNavPolicy.buildTargetUrl(18081, null))
        assertEquals(
            "http://127.0.0.1:18081/c/abc-123",
            WorkspaceNavPolicy.buildTargetUrl(18081, "  abc-123  ")
        )
    }

    @Test
    fun stripUrlHashRemovesStaleBootstrapTokenFragment() {
        assertEquals(
            "http://127.0.0.1:18081/c/cid-1",
            WorkspaceNavPolicy.stripUrlHash("http://127.0.0.1:18081/c/cid-1#t=old_expired")
        )
        assertEquals(
            "http://127.0.0.1:18081/",
            WorkspaceNavPolicy.stripUrlHash("http://127.0.0.1:18081/")
        )
        assertEquals("", WorkspaceNavPolicy.stripUrlHash(null))
    }

    @Test
    fun shouldLoadOnConnectedHandlesSamePortReconnectAndPreventsDoubleLoad() {
        // 1. Gateway restarted on same port 18081 after reconnect -> MUST reload
        assertTrue(
            WorkspaceNavPolicy.shouldLoadOnConnected(
                initialLoadDeferred = false,
                wasReconnecting = true,
                currentPort = 18081,
                newPort = 18081,
                hasCompletedCleanLoad = false,
                isLoadInFlight = false
            )
        )
        // 2. Initial load was deferred while waiting for tunnel/sync -> MUST load
        assertTrue(
            WorkspaceNavPolicy.shouldLoadOnConnected(
                initialLoadDeferred = true,
                wasReconnecting = false,
                currentPort = 18081,
                newPort = 18081,
                hasCompletedCleanLoad = false,
                isLoadInFlight = false
            )
        )
        // 3. Initial load already started and still in flight on same port -> MUST NOT double load
        assertFalse(
            WorkspaceNavPolicy.shouldLoadOnConnected(
                initialLoadDeferred = false,
                wasReconnecting = false,
                currentPort = 18081,
                newPort = 18081,
                hasCompletedCleanLoad = false,
                isLoadInFlight = true
            )
        )
        // 4. Already cleanly loaded on same port, returning from background -> MUST NOT reload
        assertFalse(
            WorkspaceNavPolicy.shouldLoadOnConnected(
                initialLoadDeferred = false,
                wasReconnecting = false,
                currentPort = 18081,
                newPort = 18081,
                hasCompletedCleanLoad = true,
                isLoadInFlight = false
            )
        )
        // 5. Port changed (e.g. SSH new ephemeral localPort) -> MUST reload
        assertTrue(
            WorkspaceNavPolicy.shouldLoadOnConnected(
                initialLoadDeferred = false,
                wasReconnecting = false,
                currentPort = 41000,
                newPort = 41001,
                hasCompletedCleanLoad = true,
                isLoadInFlight = false
            )
        )
    }

    @Test
    fun isCriticalAssetPathIdentifiesMainBundles() {
        assertTrue(WorkspaceNavPolicy.isCriticalAssetPath("/main.js"))
        assertTrue(WorkspaceNavPolicy.isCriticalAssetPath("/prism_bundle.js"))
        assertFalse(WorkspaceNavPolicy.isCriticalAssetPath("/favicon.ico"))
        assertFalse(WorkspaceNavPolicy.isCriticalAssetPath(null))
    }

    @Test
    fun buildSpaNavigateJsQuotesCascadeIdAndGuardsBlankOrLoginStates() {
        val js = WorkspaceNavPolicy.buildSpaNavigateJs("1b4c503d-f4d7")
        assertTrue(js.contains("\"1b4c503d-f4d7\""))
        assertTrue(js.contains("__HAKIMI_COMPANION_BRIDGE_READY__"))
        assertTrue(js.contains("root.childElementCount === 0"))
        assertTrue(js.contains("history.pushState"))
        assertTrue(js.contains("通过 Google 继续"))
    }
}
