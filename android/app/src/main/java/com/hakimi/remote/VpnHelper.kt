package com.hakimi.remote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.util.Locale

data class VpnAppInfo(
    val packageName: String,
    val label: String
)

/**
 * Generic, vendor-agnostic intranet host classifier and installed Android VPN app helper.
 *
 * Uses Android's standard `android.net.VpnService` service-intent query so any installed
 * enterprise/intranet VPN app (Tailscale, WireGuard, OpenVPN, GlobalProtect, AnyConnect,
 * enterprise zero-trust clients, etc.) is discovered dynamically without hardcoding vendor packages.
 */
object VpnHelper {

    const val VPN_PREF_AUTO = ""
    const val VPN_PREF_NONE = "none"

    private const val ACTION_VPN_SERVICE = "android.net.VpnService"

    private val PROXY_STYLE_KEYWORDS = listOf(
        "clash",
        "v2ray",
        "singbox",
        "sing-box",
        "nekobox",
        "nekoray",
        "shadowsocks",
        "surfboard",
        "hiddify",
        "karing",
        "kitsunebi",
        "sagernet",
        "matsuri",
        "mihomo",
        "flclash"
    )

    private val INTRANET_HOST_SUFFIXES = listOf(
        ".local",
        ".lan",
        ".internal",
        ".intranet",
        ".corp",
        ".home.arpa"
    )

    fun isLoopbackHost(host: String): Boolean {
        val h = normalizeHost(host)
        if (h.isEmpty()) return false
        if (h == "localhost" || h == "::1") return true
        val ipv4 = parseIpv4Octets(h) ?: return false
        return ipv4[0] == 127
    }

    /**
     * Returns true when [host] points to a private/intranet address that typically requires
     * either direct LAN reachability or an intranet VPN:
     * - RFC 1918 IPv4 (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`)
     * - RFC 6598 CGNAT / overlay VPN (`100.64.0.0/10`)
     * - Link-local IPv4 (`169.254.0.0/16`)
     * - IPv6 ULA (`fc00::/7`) or link-local (`fe80::/10`)
     * - Common intranet suffixes (`.local`, `.lan`, `.internal`, `.intranet`, `.corp`) or bare hostnames
     */
    fun isPrivateOrIntranetHost(host: String): Boolean {
        val h = normalizeHost(host)
        if (h.isEmpty() || isLoopbackHost(h)) return false

        val ipv4 = parseIpv4Octets(h)
        if (ipv4 != null) {
            val a = ipv4[0]
            val b = ipv4[1]
            return a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254)
        }

        if (h.contains(':')) {
            val lower = h.lowercase(Locale.US)
            return lower.startsWith("fc") ||
                lower.startsWith("fd") ||
                lower.startsWith("fe8") ||
                lower.startsWith("fe9") ||
                lower.startsWith("fea") ||
                lower.startsWith("feb")
        }

        val lower = h.lowercase(Locale.US)
        if (INTRANET_HOST_SUFFIXES.any { lower.endsWith(it) }) return true
        if (!lower.contains('.')) return true
        return false
    }

    fun isTailscaleCgnatHost(host: String): Boolean {
        val ipv4 = parseIpv4Octets(normalizeHost(host)) ?: return false
        return ipv4[0] == 100 && ipv4[1] in 64..127
    }

    internal fun isProxyStyleVpn(packageName: String, label: String): Boolean {
        val hay = "${packageName.lowercase(Locale.US)} ${label.lowercase(Locale.US)}"
        return PROXY_STYLE_KEYWORDS.any { hay.contains(it) }
    }

    internal fun isTailscaleApp(packageName: String, label: String): Boolean {
        val hay = "${packageName.lowercase(Locale.US)} ${label.lowercase(Locale.US)}"
        return hay.contains("tailscale")
    }

    /**
     * Dynamically discovers launchable third-party VPN apps installed on this device,
     * excluding this app itself and FlClash.
     *
     * Note: On Android 11+, many VPN apps declare their `VpnService` with `android:exported="false"`,
     * which hides them from `queryIntentServices(ACTION_VPN_SERVICE)`. We therefore combine
     * `queryIntentServices` with scanning launchable apps (`MAIN` + `LAUNCHER`) for any service
     * guarded by `android.permission.BIND_VPN_SERVICE`.
     */
    fun discoverIntranetVpnApps(context: Context): List<VpnAppInfo> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val candidatePkgs = LinkedHashSet<String>()

        try {
            val services = pm.queryIntentServices(Intent(ACTION_VPN_SERVICE), PackageManager.MATCH_ALL)
            for (ri in services) {
                val pkg = ri.serviceInfo?.packageName?.trim().orEmpty()
                if (pkg.isNotEmpty()) candidatePkgs.add(pkg)
            }
        } catch (_: Throwable) {
        }

        try {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = pm.queryIntentActivities(launcherIntent, 0)
            val seenLauncherPkgs = HashSet<String>(activities.size)
            for (ri in activities) {
                val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                if (pkg.isEmpty() || pkg == selfPkg || pkg == FlClashAutoStarter.FLCLASH_PACKAGE) continue
                if (!seenLauncherPkgs.add(pkg)) continue
                if (candidatePkgs.contains(pkg)) continue
                if (hasVpnServiceDeclaration(pm, pkg)) {
                    candidatePkgs.add(pkg)
                }
            }
        } catch (_: Throwable) {
        }

        val byPkg = LinkedHashMap<String, VpnAppInfo>()
        for (pkg in candidatePkgs) {
            if (pkg.isEmpty() || pkg == selfPkg || pkg == FlClashAutoStarter.FLCLASH_PACKAGE) continue
            if (byPkg.containsKey(pkg)) continue
            val launchIntent = try {
                pm.getLaunchIntentForPackage(pkg)
            } catch (_: Throwable) {
                null
            } ?: continue
            if (launchIntent.component == null && launchIntent.`package`.isNullOrBlank()) continue
            val label = try {
                val appInfo = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(appInfo)?.toString()?.trim().orEmpty().ifEmpty { pkg }
            } catch (_: Throwable) {
                pkg
            }
            byPkg[pkg] = VpnAppInfo(packageName = pkg, label = label)
        }
        return byPkg.values.sortedWith(
            compareBy<VpnAppInfo> { isProxyStyleVpn(it.packageName, it.label) }
                .thenBy { it.label.lowercase(Locale.US) }
        )
    }

    private fun hasVpnServiceDeclaration(pm: PackageManager, packageName: String): Boolean {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SERVICES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, PackageManager.GET_SERVICES)
            }
            val services = pkgInfo.services ?: return false
            services.any { it.permission == Manifest.permission.BIND_VPN_SERVICE }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Resolves the best intranet VPN app for [targetHost] from [installedApps] and [configuredPackage].
     *
     * Priority:
     * 1. Explicit [VPN_PREF_NONE] -> null (user disabled VPN quick-launch).
     * 2. Explicit package name present in [installedApps] -> that app.
     * 3. Auto mode:
     *    - For `100.64.0.0/10` (Tailscale CGNAT), prefer Tailscale if installed.
     *    - For other intranet hosts (e.g. RFC 1918 `10.x` / `172.16-31.x` / `192.168.x`),
     *      prefer non-proxy, non-Tailscale enterprise/intranet VPN apps first, then Tailscale,
     *      and avoid picking proxy clients as an intranet VPN.
     */
    fun resolvePreferredIntranetVpn(
        installedApps: List<VpnAppInfo>,
        configuredPackage: String,
        targetHost: String
    ): VpnAppInfo? {
        val pref = configuredPackage.trim()
        if (pref.equals(VPN_PREF_NONE, ignoreCase = true)) return null
        if (pref.isNotEmpty()) {
            installedApps.firstOrNull { it.packageName == pref }?.let { return it }
        }
        val candidates = installedApps.filterNot {
            it.packageName == FlClashAutoStarter.FLCLASH_PACKAGE || isProxyStyleVpn(it.packageName, it.label)
        }
        if (candidates.isEmpty()) return null
        if (isTailscaleCgnatHost(targetHost)) {
            candidates.firstOrNull { isTailscaleApp(it.packageName, it.label) }?.let { return it }
        } else {
            candidates.firstOrNull { !isTailscaleApp(it.packageName, it.label) }?.let { return it }
        }
        return candidates.first()
    }

    fun resolvePreferredIntranetVpn(
        context: Context,
        configuredPackage: String,
        targetHost: String
    ): VpnAppInfo? {
        return resolvePreferredIntranetVpn(
            installedApps = discoverIntranetVpnApps(context),
            configuredPackage = configuredPackage,
            targetHost = targetHost
        )
    }

    fun launchVpnApp(context: Context, packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun normalizeHost(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length > 2) {
            trimmed.substring(1, trimmed.length - 1).trim()
        } else {
            trimmed
        }
    }

    private fun parseIpv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || part.any { !it.isDigit() }) return null
            val v = part.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }
}
