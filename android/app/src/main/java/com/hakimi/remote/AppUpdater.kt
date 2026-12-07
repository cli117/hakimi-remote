package com.hakimi.remote

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class ReleaseInfo(
    val versionName: String,
    val versionCode: Int,
    val tagName: String,
    val apkUrl: String,
    val sha256: String,
    val notes: String,
    val releasePageUrl: String
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val latestVersionName: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

object AppUpdater {

    private const val USER_AGENT = "HakimiRemote-Android/${BuildConfig.VERSION_NAME}"
    private const val MAX_REDIRECTS = 5
    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )
    private val REPO_PATTERN = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")
    private val SEMVER_PATTERN = Regex("^v?(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:[-+].*)?$", RegexOption.IGNORE_CASE)
    private val ioExec = Executors.newSingleThreadExecutor()

    @Volatile
    private var pendingInstallApk: File? = null

    fun normalizeRepo(raw: String): String {
        var s = raw.trim()
        s = s.removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removeSuffix("/")
            .removeSuffix(".git")
        if (!REPO_PATTERN.matches(s)) {
            throw IllegalArgumentException("无效的 GitHub 仓库格式，应为 owner/repo")
        }
        return s
    }

    fun isAllowedDownloadUrl(rawUrl: String): Boolean {
        return try {
            val uri = URI(rawUrl.trim())
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = (uri.host ?: "").lowercase(Locale.US)
            ALLOWED_HOSTS.contains(host)
        } catch (_: Throwable) {
            false
        }
    }

    fun parseSemver(raw: String): Triple<Int, Int, Int>? {
        val m = SEMVER_PATTERN.matchEntire(raw.trim()) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: 0
        val patch = m.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: 0
        return Triple(major, minor, patch)
    }

    fun isNewerVersion(
        remoteVersionName: String,
        remoteVersionCode: Int,
        currentVersionName: String,
        currentVersionCode: Int
    ): Boolean {
        val rSem = parseSemver(remoteVersionName)
        val cSem = parseSemver(currentVersionName)
        if (rSem != null && cSem != null) {
            if (rSem.first != cSem.first) return rSem.first > cSem.first
            if (rSem.second != cSem.second) return rSem.second > cSem.second
            if (rSem.third != cSem.third) return rSem.third > cSem.third
            return remoteVersionCode > 0 && remoteVersionCode > currentVersionCode
        }
        if (remoteVersionCode > 0 && remoteVersionCode != currentVersionCode) {
            return remoteVersionCode > currentVersionCode
        }
        return remoteVersionName.trim().removePrefix("v") != currentVersionName.trim().removePrefix("v")
    }

    fun extractTagFromLatestRedirect(location: String): String? {
        val trimmed = location.trim()
        val idx = trimmed.indexOf("/releases/tag/")
        if (idx < 0) return null
        val tag = trimmed.substring(idx + "/releases/tag/".length)
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
        return tag.ifEmpty { null }
    }

    fun parseLatestJson(repo: String, rawJson: String): ReleaseInfo {
        val normRepo = normalizeRepo(repo)
        val obj = JSONObject(rawJson)
        val tagName = obj.optString("tagName", "").trim().ifEmpty {
            val vn = obj.optString("versionName", "").trim()
            if (vn.startsWith("v")) vn else if (vn.isNotEmpty()) "v$vn" else ""
        }
        val versionName = obj.optString("versionName", "").trim().ifEmpty {
            tagName.removePrefix("v")
        }
        if (versionName.isEmpty()) {
            throw IllegalArgumentException("latest.json 缺少 versionName")
        }
        val versionCode = obj.optInt("versionCode", 0)
        val apkUrl = obj.optString("apkUrl", "").trim().ifEmpty {
            val asset = obj.optString("apkName", "hakimi-remote-$tagName.apk").trim()
            "https://github.com/$normRepo/releases/download/$tagName/$asset"
        }
        if (!isAllowedDownloadUrl(apkUrl)) {
            throw IllegalArgumentException("不信任的 APK 下载地址：$apkUrl")
        }
        val sha256 = obj.optString("sha256", "").trim().lowercase(Locale.US)
        if (sha256.isNotEmpty() && !sha256.matches(Regex("^[a-f0-9]{64}$"))) {
            throw IllegalArgumentException("latest.json 中 sha256 格式无效")
        }
        val notes = obj.optString("notes", "").trim()
        val releasePageUrl = if (tagName.isNotEmpty()) {
            "https://github.com/$normRepo/releases/tag/$tagName"
        } else {
            "https://github.com/$normRepo/releases/latest"
        }
        return ReleaseInfo(
            versionName = versionName.removePrefix("v"),
            versionCode = versionCode,
            tagName = tagName.ifEmpty { "v${versionName.removePrefix("v")}" },
            apkUrl = apkUrl,
            sha256 = sha256,
            notes = notes,
            releasePageUrl = releasePageUrl
        )
    }

    fun checkForUpdateSync(
        repo: String,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Int = BuildConfig.VERSION_CODE
    ): UpdateCheckResult {
        return try {
            val normRepo = normalizeRepo(repo)
            val release = fetchLatestRelease(normRepo)
                ?: return UpdateCheckResult.UpToDate(currentVersionName)
            if (isNewerVersion(release.versionName, release.versionCode, currentVersionName, currentVersionCode)) {
                UpdateCheckResult.UpdateAvailable(release)
            } else {
                UpdateCheckResult.UpToDate(release.versionName)
            }
        } catch (e: Throwable) {
            UpdateCheckResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun openFollowRedirects(initialUrl: String, method: String = "GET", timeoutMs: Int = 10_000): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!isAllowedDownloadUrl(currentUrl)) {
                throw SecurityException("拒绝访问非白名单更新地址：$currentUrl")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) {
                    throw IllegalStateException("重定向缺少 Location 头 (HTTP $code)")
                }
                currentUrl = URL(URL(currentUrl), loc).toString()
                continue
            }
            return conn
        }
        throw IllegalStateException("重定向次数过多")
    }

    private fun fetchLatestRelease(normRepo: String): ReleaseInfo? {
        // 1. Primary: GitHub Release latest.json asset (zero api.github.com quota usage)
        val manifestUrl = "https://github.com/$normRepo/releases/latest/download/latest.json"
        val conn = openFollowRedirects(manifestUrl, "GET", 10_000)
        try {
            val code = conn.responseCode
            if (code == 200) {
                val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                return parseLatestJson(normRepo, body)
            }
            if (code != 404) {
                throw IllegalStateException("检查更新失败 (HTTP $code)")
            }
        } finally {
            conn.disconnect()
        }

        // 2. Fallback: inspect 302 Location of /releases/latest (also zero api.github.com usage)
        val latestPageUrl = "https://github.com/$normRepo/releases/latest"
        val headConn = (URL(latestPageUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("User-Agent", USER_AGENT)
        }
        val tag = try {
            val code = headConn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                extractTagFromLatestRedirect(headConn.getHeaderField("Location") ?: "")
            } else {
                null
            }
        } finally {
            headConn.disconnect()
        } ?: return null

        val cleanVer = tag.removePrefix("v")
        val candidateUrls = listOf(
            "https://github.com/$normRepo/releases/download/$tag/hakimi-remote-$tag.apk",
            "https://github.com/$normRepo/releases/download/$tag/hakimi-remote.apk",
            "https://github.com/$normRepo/releases/download/$tag/app-release.apk"
        )
        val resolvedApkUrl = candidateUrls.firstOrNull { url ->
            try {
                val c = openFollowRedirects(url, "HEAD", 8_000)
                try { c.responseCode == 200 } finally { c.disconnect() }
            } catch (_: Throwable) {
                false
            }
        } ?: candidateUrls.first()

        return ReleaseInfo(
            versionName = cleanVer,
            versionCode = 0,
            tagName = tag,
            apkUrl = resolvedApkUrl,
            sha256 = "",
            notes = "",
            releasePageUrl = "https://github.com/$normRepo/releases/tag/$tag"
        )
    }

    fun cleanupCachedApks(context: Context) {
        try {
            val dir = File(context.cacheDir, "updates")
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { f ->
                    try { f.delete() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        cancelled: AtomicBoolean,
        onProgress: (Long, Long) -> Unit
    ): File {
        if (!isAllowedDownloadUrl(release.apkUrl)) {
            throw SecurityException("拒绝从非 GitHub 官方域名下载 APK")
        }
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val safeVer = release.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val finalFile = File(dir, "hakimi-remote-$safeVer.apk")
        val tmpFile = File(dir, "hakimi-remote-$safeVer.apk.tmp")
        if (tmpFile.exists()) tmpFile.delete()

        val conn = openFollowRedirects(release.apkUrl, "GET", 25_000)
        try {
            val code = conn.responseCode
            if (code != 200) {
                throw IllegalStateException("下载安装包失败 (HTTP $code)")
            }
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            val buf = ByteArray(16 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { out ->
                    while (true) {
                        if (cancelled.get()) {
                            throw InterruptedException("已取消下载")
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        onProgress(downloaded, total)
                    }
                    out.fd.sync()
                }
            }

            if (release.sha256.isNotEmpty()) {
                val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualHex.equals(release.sha256, ignoreCase = true)) {
                    tmpFile.delete()
                    throw IllegalStateException("APK SHA-256 校验失败，已中止安装")
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            return finalFile
        } catch (e: Throwable) {
            try { tmpFile.delete() } catch (_: Throwable) {}
            throw e
        } finally {
            conn.disconnect()
        }
    }

    fun resumePendingInstallIfPermitted(activity: Activity) {
        val apk = pendingInstallApk ?: return
        if (!apk.isFile) {
            pendingInstallApk = null
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            launchSystemInstaller(activity, apk)
        }
    }

    fun checkAsync(
        context: Context,
        onResult: (UpdateCheckResult) -> Unit
    ) {
        val repo = ConfigStore(context).load().updateRepo.ifBlank { BuildConfig.DEFAULT_UPDATE_REPO }
        ioExec.execute {
            val result = checkForUpdateSync(repo, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
            onResult(result)
        }
    }

    fun checkAndPrompt(activity: Activity, silent: Boolean = false) {
        if (!silent) {
            Toast.makeText(activity, "正在检查 GitHub Release 更新…", Toast.LENGTH_SHORT).show()
        }
        checkAsync(activity.applicationContext) { result ->
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                when (result) {
                    is UpdateCheckResult.UpdateAvailable -> showUpdatePromptDialog(activity, result.release)
                    is UpdateCheckResult.UpToDate -> {
                        if (!silent) {
                            Toast.makeText(activity, "当前已是最新版本 (v${BuildConfig.VERSION_NAME})", Toast.LENGTH_SHORT).show()
                        }
                    }
                    is UpdateCheckResult.Error -> {
                        if (!silent) {
                            Toast.makeText(activity, "检查更新失败：${result.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    fun showUpdatePromptDialog(activity: Activity, release: ReleaseInfo) {
        val msgBuilder = StringBuilder()
        msgBuilder.append("当前版本：v${BuildConfig.VERSION_NAME}\n")
        msgBuilder.append("最新版本：v${release.versionName}")
        if (release.versionCode > 0) msgBuilder.append(" (build ${release.versionCode})")
        if (release.sha256.isNotEmpty()) {
            msgBuilder.append("\n校验：SHA-256 (${release.sha256.take(12)}…)")
        }
        if (release.notes.isNotBlank()) {
            msgBuilder.append("\n\n更新内容：\n").append(release.notes)
        }

        AlertDialog.Builder(activity)
            .setTitle("发现新版本 v${release.versionName}")
            .setMessage(msgBuilder.toString())
            .setPositiveButton("立即下载并安装") { _, _ ->
                startDownloadAndInstall(activity, release)
            }
            .setNeutralButton("查看 Release") { _, _ ->
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.releasePageUrl)))
                } catch (_: Throwable) {
                }
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun startDownloadAndInstall(activity: Activity, release: ReleaseInfo) {
        val cancelled = AtomicBoolean(false)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 36, 56, 20)
        }
        val tvStatus = TextView(activity).apply {
            text = "正在连接 GitHub 下载 v${release.versionName}…"
            textSize = 13.5f
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 24 }
        }
        container.addView(tvStatus)
        container.addView(progressBar)

        val dlg = AlertDialog.Builder(activity)
            .setTitle("正在下载更新")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> cancelled.set(true) }
            .create()
        dlg.show()

        val appCtx = activity.applicationContext
        ioExec.execute {
            try {
                val apkFile = downloadApk(appCtx, release, cancelled) { downloaded, total ->
                    activity.runOnUiThread {
                        if (!dlg.isShowing) return@runOnUiThread
                        if (total > 0) {
                            val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            progressBar.isIndeterminate = false
                            progressBar.progress = pct
                            tvStatus.text = String.format(
                                Locale.US,
                                "已下载 %.1f MB / %.1f MB (%d%%)",
                                downloaded / 1048576.0,
                                total / 1048576.0,
                                pct
                            )
                        } else {
                            progressBar.isIndeterminate = true
                            tvStatus.text = String.format(Locale.US, "已下载 %.1f MB…", downloaded / 1048576.0)
                        }
                    }
                }
                activity.runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    installApkOrRequestPermission(activity, apkFile)
                }
            } catch (e: Throwable) {
                activity.runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    if (cancelled.get()) {
                        Toast.makeText(activity, "已取消更新下载", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(activity, "下载失败：${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun installApkOrRequestPermission(activity: Activity, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            AlertDialog.Builder(activity)
                .setTitle("需要开启安装权限")
                .setMessage("安装包已下载校验完成。首次在 App 内更新需授权「允许来自此来源的应用」，授权后返回即可自动调起安装。")
                .setPositiveButton("去开启") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                    activity.startActivity(intent)
                }
                .setNegativeButton("取消") { _, _ -> pendingInstallApk = null }
                .show()
            return
        }
        launchSystemInstaller(activity, apkFile)
    }

    private fun launchSystemInstaller(activity: Activity, apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Throwable) {
            Toast.makeText(activity, "拉起系统安装器失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
