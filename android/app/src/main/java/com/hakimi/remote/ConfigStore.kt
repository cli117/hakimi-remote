package com.hakimi.remote

import android.content.Context
import org.json.JSONObject

data class TunnelConfig(
    val connectionMode: String = ConfigStore.MODE_SSH,
    val localGatewayPort: Int = ConfigStore.DEFAULT_LOCAL_PORT,
    val localWorkspaceDir: String = ConfigStore.DEFAULT_LOCAL_WORKSPACE,
    val useJumpHost: Boolean = false,
    val jumpHost: String = "",
    val jumpPort: Int = 22,
    val jumpUser: String = "",
    val targetHost: String = "",
    val targetPort: Int = 22,
    val targetUser: String = "",
    val remoteGatewayPort: Int = 18080,
    val autoStartGateway: Boolean = true,
    val privateKeyPem: String = "",
    val publicKeyOpenSsh: String = "",
    val passphrase: String = "",
    val zoomPreset: Int = 0,
    val hideStatusBar: Boolean = true,
    val assistAutoListen: Boolean = true,
    val assistTtsEnabled: Boolean = true,
    val assistIncludeScreen: Boolean = true,
    val assistEdgeGestureEnabled: Boolean = false,
    val assistEdgeCorner: Int = AssistEdgeGestureService.SIDE_LEFT_UPPER,
    val assistEdgePositionPct: Int = AssistEdgeGestureService.DEFAULT_POSITION_PCT,
    val assistEdgeLengthDp: Int = AssistEdgeGestureService.DEFAULT_LENGTH_DP,
    val assistEdgeWidthDp: Int = AssistEdgeGestureService.DEFAULT_WIDTH_DP,
    val assistEdgeDirections: Int = AssistEdgeGestureService.DIR_ALL,
    val assistWakeWordEnabled: Boolean = false,
    val assistWakeWordScreenOnly: Boolean = true,
    val assistWakeWordSensitivity: Int = WakeWordAudioProcessor.SENSITIVITY_STANDARD,
    val assistCustomWakePhonemes: List<String> = emptyList(),
    val autoStartFlClash: Boolean = true,
    val assistModelId: String = "",
    val assistModelLabel: String = "",
    val t3Forwards: String = ConfigStore.DEFAULT_T3_FORWARDS,
    val t3SshHost: String = "",
    val t3SshPort: Int = 0,
    val t3SshUser: String = "",
    val t3VpnPackage: String = VpnHelper.VPN_PREF_AUTO,
    val updateRepo: String = BuildConfig.DEFAULT_UPDATE_REPO
) {
    fun isLocalMode(): Boolean = connectionMode == ConfigStore.MODE_LOCAL

    fun isReadyForAutoConnect(): Boolean {
        if (isLocalMode()) {
            return localGatewayPort in 1..65535
        }
        if (privateKeyPem.isBlank()) return false
        if (targetHost.isBlank() || targetUser.isBlank()) return false
        if (useJumpHost && (jumpHost.isBlank() || jumpUser.isBlank())) return false
        return true
    }
}

class ConfigStore(context: Context) {
    companion object {
        const val MODE_SSH = "ssh"
        const val MODE_LOCAL = "local"
        const val DEFAULT_LOCAL_PORT = 18081
        const val DEFAULT_LOCAL_WORKSPACE = "/data/data/com.termux/files/home/workspace"
        const val DEFAULT_T3_FORWARDS = "3773:3773"
    }

    private val prefs = context.getSharedPreferences("hakimi_remote_cfg_v1", Context.MODE_PRIVATE)

    fun load(): TunnelConfig = TunnelConfig(
        connectionMode = prefs.getString("connectionMode", MODE_SSH)
            ?.takeIf { it == MODE_LOCAL || it == MODE_SSH } ?: MODE_SSH,
        localGatewayPort = prefs.getInt("localGatewayPort", DEFAULT_LOCAL_PORT).coerceIn(1, 65535),
        localWorkspaceDir = prefs.getString("localWorkspaceDir", DEFAULT_LOCAL_WORKSPACE)
            ?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_LOCAL_WORKSPACE,
        useJumpHost = prefs.getBoolean("useJumpHost", false),
        jumpHost = prefs.getString("jumpHost", "") ?: "",
        jumpPort = prefs.getInt("jumpPort", 22),
        jumpUser = prefs.getString("jumpUser", "") ?: "",
        targetHost = prefs.getString("targetHost", "") ?: "",
        targetPort = prefs.getInt("targetPort", 22),
        targetUser = prefs.getString("targetUser", "") ?: "",
        remoteGatewayPort = prefs.getInt("remoteGatewayPort", 18080),
        autoStartGateway = prefs.getBoolean("autoStartGateway", true),
        privateKeyPem = prefs.getString("privateKeyPem", "") ?: "",
        publicKeyOpenSsh = prefs.getString("publicKeyOpenSsh", "") ?: "",
        passphrase = prefs.getString("passphrase", "") ?: "",
        zoomPreset = prefs.getInt("zoomPreset", 0),
        hideStatusBar = prefs.getBoolean("hideStatusBar", true),
        assistAutoListen = prefs.getBoolean("assistAutoListen", true),
        assistTtsEnabled = prefs.getBoolean("assistTtsEnabled", true),
        assistIncludeScreen = prefs.getBoolean("assistIncludeScreen", true),
        assistEdgeGestureEnabled = prefs.getBoolean("assistEdgeGestureEnabled", false),
        assistEdgeCorner = prefs.getInt("assistEdgeCorner", AssistEdgeGestureService.SIDE_LEFT_UPPER)
            .coerceIn(AssistEdgeGestureService.SIDE_LEFT_UPPER, AssistEdgeGestureService.SIDE_RIGHT_UPPER),
        assistEdgePositionPct = prefs.getInt("assistEdgePositionPct", AssistEdgeGestureService.DEFAULT_POSITION_PCT)
            .coerceIn(AssistEdgeGestureService.MIN_POSITION_PCT, AssistEdgeGestureService.MAX_POSITION_PCT),
        assistEdgeLengthDp = prefs.getInt("assistEdgeLengthDp", AssistEdgeGestureService.DEFAULT_LENGTH_DP)
            .coerceIn(AssistEdgeGestureService.MIN_LENGTH_DP, AssistEdgeGestureService.MAX_LENGTH_DP),
        assistEdgeWidthDp = prefs.getInt("assistEdgeWidthDp", AssistEdgeGestureService.DEFAULT_WIDTH_DP)
            .coerceIn(AssistEdgeGestureService.MIN_WIDTH_DP, AssistEdgeGestureService.MAX_WIDTH_DP),
        assistEdgeDirections = AssistEdgeGestureService.normalizeDirections(
            prefs.getInt("assistEdgeDirections", AssistEdgeGestureService.DIR_ALL)
        ),
        assistWakeWordEnabled = prefs.getBoolean("assistWakeWordEnabled", false),
        assistWakeWordScreenOnly = prefs.getBoolean("assistWakeWordScreenOnly", true),
        assistWakeWordSensitivity = prefs.getInt("assistWakeWordSensitivity", WakeWordAudioProcessor.SENSITIVITY_STANDARD)
            .coerceIn(WakeWordAudioProcessor.SENSITIVITY_LOW, WakeWordAudioProcessor.SENSITIVITY_HIGH),
        assistCustomWakePhonemes = decodeCustomPhonemes(prefs.getString("assistCustomWakePhonemes", "") ?: ""),
        autoStartFlClash = prefs.getBoolean("autoStartFlClash", true),
        assistModelId = prefs.getString("assistModelId", "") ?: "",
        assistModelLabel = prefs.getString("assistModelLabel", "") ?: "",
        t3Forwards = prefs.getString("t3Forwards", DEFAULT_T3_FORWARDS)
            ?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_T3_FORWARDS,
        t3SshHost = prefs.getString("t3SshHost", "")?.trim() ?: "",
        t3SshPort = prefs.getInt("t3SshPort", 0).let { if (it in 1..65535) it else 0 },
        t3SshUser = prefs.getString("t3SshUser", "")?.trim() ?: "",
        t3VpnPackage = prefs.getString("t3VpnPackage", VpnHelper.VPN_PREF_AUTO)?.trim() ?: VpnHelper.VPN_PREF_AUTO,
        updateRepo = prefs.getString("updateRepo", BuildConfig.DEFAULT_UPDATE_REPO)
            ?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: BuildConfig.DEFAULT_UPDATE_REPO
    )

    fun save(cfg: TunnelConfig) {
        val normMode = if (cfg.connectionMode == MODE_LOCAL) MODE_LOCAL else MODE_SSH
        prefs.edit()
            .putString("connectionMode", normMode)
            .putInt("localGatewayPort", cfg.localGatewayPort.coerceIn(1, 65535))
            .putString("localWorkspaceDir", cfg.localWorkspaceDir.trim().ifEmpty { DEFAULT_LOCAL_WORKSPACE })
            .putBoolean("useJumpHost", cfg.useJumpHost)
            .putString("jumpHost", cfg.jumpHost.trim())
            .putInt("jumpPort", cfg.jumpPort.coerceIn(1, 65535))
            .putString("jumpUser", cfg.jumpUser.trim())
            .putString("targetHost", cfg.targetHost.trim())
            .putInt("targetPort", cfg.targetPort.coerceIn(1, 65535))
            .putString("targetUser", cfg.targetUser.trim())
            .putInt("remoteGatewayPort", cfg.remoteGatewayPort.coerceIn(1, 65535))
            .putBoolean("autoStartGateway", cfg.autoStartGateway)
            .putString("privateKeyPem", cfg.privateKeyPem.trim())
            .putString("publicKeyOpenSsh", cfg.publicKeyOpenSsh.trim())
            .putString("passphrase", cfg.passphrase)
            .putInt("zoomPreset", cfg.zoomPreset.coerceIn(0, 2))
            .putBoolean("hideStatusBar", cfg.hideStatusBar)
            .putBoolean("assistAutoListen", cfg.assistAutoListen)
            .putBoolean("assistTtsEnabled", cfg.assistTtsEnabled)
            .putBoolean("assistIncludeScreen", cfg.assistIncludeScreen)
            .putBoolean("assistEdgeGestureEnabled", cfg.assistEdgeGestureEnabled)
            .putInt(
                "assistEdgeCorner",
                cfg.assistEdgeCorner.coerceIn(
                    AssistEdgeGestureService.SIDE_LEFT_UPPER,
                    AssistEdgeGestureService.SIDE_RIGHT_UPPER
                )
            )
            .putInt(
                "assistEdgePositionPct",
                cfg.assistEdgePositionPct.coerceIn(
                    AssistEdgeGestureService.MIN_POSITION_PCT,
                    AssistEdgeGestureService.MAX_POSITION_PCT
                )
            )
            .putInt(
                "assistEdgeLengthDp",
                cfg.assistEdgeLengthDp.coerceIn(
                    AssistEdgeGestureService.MIN_LENGTH_DP,
                    AssistEdgeGestureService.MAX_LENGTH_DP
                )
            )
            .putInt(
                "assistEdgeWidthDp",
                cfg.assistEdgeWidthDp.coerceIn(
                    AssistEdgeGestureService.MIN_WIDTH_DP,
                    AssistEdgeGestureService.MAX_WIDTH_DP
                )
            )
            .putInt(
                "assistEdgeDirections",
                AssistEdgeGestureService.normalizeDirections(cfg.assistEdgeDirections)
            )
            .putBoolean("assistWakeWordEnabled", cfg.assistWakeWordEnabled)
            .putBoolean("assistWakeWordScreenOnly", cfg.assistWakeWordScreenOnly)
            .putInt(
                "assistWakeWordSensitivity",
                cfg.assistWakeWordSensitivity.coerceIn(
                    WakeWordAudioProcessor.SENSITIVITY_LOW,
                    WakeWordAudioProcessor.SENSITIVITY_HIGH
                )
            )
            .putString("assistCustomWakePhonemes", encodeCustomPhonemes(cfg.assistCustomWakePhonemes))
            .putBoolean("autoStartFlClash", cfg.autoStartFlClash)
            .putString("assistModelId", cfg.assistModelId.trim())
            .putString("assistModelLabel", cfg.assistModelLabel.trim())
            .putString("t3Forwards", cfg.t3Forwards.trim().ifEmpty { DEFAULT_T3_FORWARDS })
            .putString("t3SshHost", cfg.t3SshHost.trim())
            .putInt("t3SshPort", if (cfg.t3SshPort in 1..65535) cfg.t3SshPort else 0)
            .putString("t3SshUser", cfg.t3SshUser.trim())
            .putString("t3VpnPackage", cfg.t3VpnPackage.trim())
            .putString("updateRepo", cfg.updateRepo.trim().ifEmpty { BuildConfig.DEFAULT_UPDATE_REPO })
            .apply()
    }

    fun saveT3Prefs(
        forwards: String? = null,
        sshHost: String? = null,
        sshPort: Int? = null,
        sshUser: String? = null,
        vpnPackage: String? = null
    ) {
        val editor = prefs.edit()
        if (forwards != null) {
            editor.putString("t3Forwards", forwards.trim().ifEmpty { DEFAULT_T3_FORWARDS })
        }
        if (sshHost != null) editor.putString("t3SshHost", sshHost.trim())
        if (sshPort != null) editor.putInt("t3SshPort", if (sshPort in 1..65535) sshPort else 0)
        if (sshUser != null) editor.putString("t3SshUser", sshUser.trim())
        if (vpnPackage != null) editor.putString("t3VpnPackage", vpnPackage.trim())
        editor.apply()
    }

    fun saveConnectionMode(mode: String) {
        val normMode = if (mode == MODE_LOCAL) MODE_LOCAL else MODE_SSH
        prefs.edit().putString("connectionMode", normMode).apply()
    }

    fun saveUpdateRepo(repo: String) {
        prefs.edit().putString("updateRepo", repo.trim().ifEmpty { BuildConfig.DEFAULT_UPDATE_REPO }).apply()
    }

    fun saveZoomPreset(preset: Int) {
        prefs.edit().putInt("zoomPreset", preset.coerceIn(0, 2)).apply()
    }

    fun saveHideStatusBar(hide: Boolean) {
        prefs.edit().putBoolean("hideStatusBar", hide).apply()
    }

    fun saveAssistPrefs(
        autoListen: Boolean? = null,
        ttsEnabled: Boolean? = null,
        includeScreen: Boolean? = null,
        edgeGestureEnabled: Boolean? = null,
        edgeCorner: Int? = null,
        edgePositionPct: Int? = null,
        edgeLengthDp: Int? = null,
        edgeWidthDp: Int? = null,
        edgeDirections: Int? = null,
        wakeWordEnabled: Boolean? = null,
        wakeWordScreenOnly: Boolean? = null,
        wakeWordSensitivity: Int? = null,
        customWakePhonemes: List<String>? = null,
        autoStartFlClash: Boolean? = null,
        modelId: String? = null,
        modelLabel: String? = null
    ) {
        val editor = prefs.edit()
        if (autoListen != null) editor.putBoolean("assistAutoListen", autoListen)
        if (ttsEnabled != null) editor.putBoolean("assistTtsEnabled", ttsEnabled)
        if (includeScreen != null) editor.putBoolean("assistIncludeScreen", includeScreen)
        if (edgeGestureEnabled != null) editor.putBoolean("assistEdgeGestureEnabled", edgeGestureEnabled)
        if (edgeCorner != null) {
            editor.putInt(
                "assistEdgeCorner",
                edgeCorner.coerceIn(
                    AssistEdgeGestureService.SIDE_LEFT_UPPER,
                    AssistEdgeGestureService.SIDE_RIGHT_UPPER
                )
            )
        }
        if (edgePositionPct != null) {
            editor.putInt(
                "assistEdgePositionPct",
                edgePositionPct.coerceIn(
                    AssistEdgeGestureService.MIN_POSITION_PCT,
                    AssistEdgeGestureService.MAX_POSITION_PCT
                )
            )
        }
        if (edgeLengthDp != null) {
            editor.putInt(
                "assistEdgeLengthDp",
                edgeLengthDp.coerceIn(
                    AssistEdgeGestureService.MIN_LENGTH_DP,
                    AssistEdgeGestureService.MAX_LENGTH_DP
                )
            )
        }
        if (edgeWidthDp != null) {
            editor.putInt(
                "assistEdgeWidthDp",
                edgeWidthDp.coerceIn(
                    AssistEdgeGestureService.MIN_WIDTH_DP,
                    AssistEdgeGestureService.MAX_WIDTH_DP
                )
            )
        }
        if (edgeDirections != null) {
            editor.putInt(
                "assistEdgeDirections",
                AssistEdgeGestureService.normalizeDirections(edgeDirections)
            )
        }
        if (wakeWordEnabled != null) editor.putBoolean("assistWakeWordEnabled", wakeWordEnabled)
        if (wakeWordScreenOnly != null) editor.putBoolean("assistWakeWordScreenOnly", wakeWordScreenOnly)
        if (wakeWordSensitivity != null) {
            editor.putInt(
                "assistWakeWordSensitivity",
                wakeWordSensitivity.coerceIn(
                    WakeWordAudioProcessor.SENSITIVITY_LOW,
                    WakeWordAudioProcessor.SENSITIVITY_HIGH
                )
            )
        }
        if (customWakePhonemes != null) {
            editor.putString("assistCustomWakePhonemes", encodeCustomPhonemes(customWakePhonemes))
        }
        if (autoStartFlClash != null) editor.putBoolean("autoStartFlClash", autoStartFlClash)
        if (modelId != null) editor.putString("assistModelId", modelId.trim())
        if (modelLabel != null) editor.putString("assistModelLabel", modelLabel.trim())
        editor.apply()
    }

    private fun encodeCustomPhonemes(lines: List<String>): String {
        return lines.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")
    }

    private fun decodeCustomPhonemes(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
    }

    fun importJson(rawJson: String): TunnelConfig {
        val obj = JSONObject(rawJson.trim())
        val cur = load()
        val rawMode = obj.optString("connectionMode", cur.connectionMode)
        val normMode = if (rawMode == MODE_LOCAL) MODE_LOCAL else MODE_SSH
        val updated = cur.copy(
            connectionMode = if (obj.has("connectionMode")) normMode else cur.connectionMode,
            localGatewayPort = obj.optInt("localGatewayPort", cur.localGatewayPort),
            localWorkspaceDir = if (obj.has("localWorkspaceDir")) obj.optString("localWorkspaceDir", cur.localWorkspaceDir) else cur.localWorkspaceDir,
            useJumpHost = if (obj.has("useJumpHost")) obj.optBoolean("useJumpHost", cur.useJumpHost) else cur.useJumpHost,
            jumpHost = obj.optString("jumpHost", cur.jumpHost),
            jumpPort = obj.optInt("jumpPort", cur.jumpPort),
            jumpUser = obj.optString("jumpUser", cur.jumpUser),
            targetHost = obj.optString("targetHost", cur.targetHost),
            targetPort = obj.optInt("targetPort", cur.targetPort),
            targetUser = obj.optString("targetUser", cur.targetUser),
            remoteGatewayPort = obj.optInt("remoteGatewayPort", cur.remoteGatewayPort),
            autoStartGateway = if (obj.has("autoStartGateway")) obj.optBoolean("autoStartGateway", cur.autoStartGateway) else cur.autoStartGateway,
            privateKeyPem = if (obj.has("privateKeyPem")) obj.optString("privateKeyPem", cur.privateKeyPem) else cur.privateKeyPem,
            publicKeyOpenSsh = if (obj.has("publicKeyOpenSsh")) obj.optString("publicKeyOpenSsh", cur.publicKeyOpenSsh) else cur.publicKeyOpenSsh,
            passphrase = if (obj.has("passphrase")) obj.optString("passphrase", cur.passphrase) else cur.passphrase,
            hideStatusBar = if (obj.has("hideStatusBar")) obj.optBoolean("hideStatusBar", cur.hideStatusBar) else cur.hideStatusBar,
            t3Forwards = if (obj.has("t3Forwards")) obj.optString("t3Forwards", cur.t3Forwards) else cur.t3Forwards,
            t3SshHost = if (obj.has("t3SshHost")) obj.optString("t3SshHost", cur.t3SshHost) else cur.t3SshHost,
            t3SshPort = if (obj.has("t3SshPort")) obj.optInt("t3SshPort", cur.t3SshPort) else cur.t3SshPort,
            t3SshUser = if (obj.has("t3SshUser")) obj.optString("t3SshUser", cur.t3SshUser) else cur.t3SshUser,
            t3VpnPackage = if (obj.has("t3VpnPackage")) obj.optString("t3VpnPackage", cur.t3VpnPackage) else cur.t3VpnPackage,
            updateRepo = if (obj.has("updateRepo")) obj.optString("updateRepo", cur.updateRepo) else cur.updateRepo
        )
        save(updated)
        return updated
    }
}
