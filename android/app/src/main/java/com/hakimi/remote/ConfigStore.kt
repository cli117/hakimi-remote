package com.hakimi.remote

import android.content.Context
import org.json.JSONObject

data class TunnelConfig(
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
    val updateRepo: String = BuildConfig.DEFAULT_UPDATE_REPO
) {
    fun isReadyForAutoConnect(): Boolean {
        if (privateKeyPem.isBlank()) return false
        if (targetHost.isBlank() || targetUser.isBlank()) return false
        if (useJumpHost && (jumpHost.isBlank() || jumpUser.isBlank())) return false
        return true
    }
}

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("hakimi_remote_cfg_v1", Context.MODE_PRIVATE)

    fun load(): TunnelConfig = TunnelConfig(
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
        updateRepo = prefs.getString("updateRepo", BuildConfig.DEFAULT_UPDATE_REPO)
            ?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: BuildConfig.DEFAULT_UPDATE_REPO
    )

    fun save(cfg: TunnelConfig) {
        prefs.edit()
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
            .putString("updateRepo", cfg.updateRepo.trim().ifEmpty { BuildConfig.DEFAULT_UPDATE_REPO })
            .apply()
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

    fun importJson(rawJson: String): TunnelConfig {
        val obj = JSONObject(rawJson.trim())
        val cur = load()
        val updated = cur.copy(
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
            updateRepo = if (obj.has("updateRepo")) obj.optString("updateRepo", cur.updateRepo) else cur.updateRepo
        )
        save(updated)
        return updated
    }
}
