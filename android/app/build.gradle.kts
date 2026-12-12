import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

fun downloadVerifiedFile(urlStr: String, destFile: File, expectedSha256: String): File {
    if (destFile.isFile && sha256Hex(destFile).equals(expectedSha256, ignoreCase = true)) {
        return destFile
    }
    destFile.parentFile?.mkdirs()
    val tmp = File(destFile.parentFile, "${destFile.name}.tmp.${System.currentTimeMillis()}")
    try {
        var cur = urlStr
        var conn: HttpURLConnection? = null
        for (hop in 0 until 8) {
            val c = (URL(cur).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 120_000
                setRequestProperty("User-Agent", "HakimiRemoteGradle/1.3")
            }
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw GradleException("Redirect without Location for $cur")
                cur = URL(URL(cur), loc).toString()
                continue
            }
            if (code != 200) {
                c.disconnect()
                throw GradleException("HTTP $code downloading $cur")
            }
            conn = c
            break
        }
        val activeConn = conn ?: throw GradleException("Too many redirects downloading $urlStr")
        try {
            activeConn.inputStream.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
        } finally {
            activeConn.disconnect()
        }
        val actual = sha256Hex(tmp)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw GradleException("SHA-256 mismatch for ${destFile.name}: expected=$expectedSha256 actual=$actual")
        }
        if (destFile.exists()) destFile.delete()
        if (!tmp.renameTo(destFile)) {
            tmp.copyTo(destFile, overwrite = true)
            tmp.delete()
        }
        return destFile
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}

val sherpaCacheDir = rootProject.projectDir.resolve(".cache/sherpa-onnx")
val sherpaAarFile = downloadVerifiedFile(
    urlStr = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar",
    destFile = sherpaCacheDir.resolve("sherpa-onnx-static-link-onnxruntime-2.0.4.aar"),
    expectedSha256 = "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087"
)
val kwsModelTarUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20.tar.bz2"
val kwsModelTarSha256 = "68447f4fbc67e70eee3a93961f36e81e98f47aef73ce7e7ca00885c6cd3616a6"
val kwsModelTarFile = sherpaCacheDir.resolve("sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20.tar.bz2")
val generatedKwsAssetsDir = layout.buildDirectory.dir("generated/hakimiKwsAssets")

val gatewaySourceFile = rootProject.projectDir.resolve("../gateway/gateway.js").canonicalFile
val localRuntimeSourceFile = rootProject.projectDir.resolve("../gateway/local-runtime.js").canonicalFile
val generatedGatewayAssetsDir = layout.buildDirectory.dir("generated/hakimiAssets")

val syncKwsModelAssets = tasks.register("syncKwsModelAssets") {
    outputs.dir(generatedKwsAssetsDir)
    doLast {
        val tarFile = downloadVerifiedFile(kwsModelTarUrl, kwsModelTarFile, kwsModelTarSha256)
        val outKwsDir = generatedKwsAssetsDir.get().asFile.resolve("kws")
        outKwsDir.mkdirs()

        val requiredFiles = listOf(
            "encoder-epoch-13-avg-2-chunk-8-left-64.int8.onnx",
            "decoder-epoch-13-avg-2-chunk-8-left-64.onnx",
            "joiner-epoch-13-avg-2-chunk-8-left-64.int8.onnx",
            "tokens.txt"
        )
        // Clean out older chunk-16 files if switching from a cached build directory
        outKwsDir.listFiles()?.forEach { f ->
            if (f.name.contains("chunk-16")) f.delete()
        }
        val allPresent = requiredFiles.all { outKwsDir.resolve(it).isFile }
        if (!allPresent) {
            val extractTmp = layout.buildDirectory.dir("tmp/kws-extract").get().asFile
            if (extractTmp.exists()) extractTmp.deleteRecursively()
            extractTmp.mkdirs()
            val proc = ProcessBuilder("tar", "-xjf", tarFile.absolutePath, "-C", extractTmp.absolutePath)
                .redirectErrorStream(true)
                .start()
            val tarOut = proc.inputStream.bufferedReader().readText()
            val rc = proc.waitFor()
            if (rc != 0) {
                throw GradleException("Failed to extract KWS model tarball (exit=$rc): $tarOut")
            }
            val srcDir = extractTmp.resolve("sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20")
            for (name in requiredFiles) {
                val src = srcDir.resolve(name)
                if (!src.isFile) throw GradleException("Missing expected KWS model file: ${src.absolutePath}")
                src.copyTo(outKwsDir.resolve(name), overwrite = true)
            }
            extractTmp.deleteRecursively()
        }

        // Bilingual phoneme lexicon strictly tuned for "嘿 Gemini / Hey Gemini" across all Mandarin tones & accents
        val keywordsContent = listOf(
            "HH EY1 JH EH1 M AH0 N AY2 @嘿Gemini",
            "HH EY1 JH EH1 M AH0 N AY1 @嘿Gemini",
            "HH EY1 JH EH1 M IH0 N AY2 @嘿Gemini",
            "HH EY1 JH EH1 M IY0 N AY1 @嘿Gemini",
            "HH EY1 JH EH1 M AH0 N IY0 @嘿Gemini",
            "HH EY1 JH EH1 M IH0 N IY0 @嘿Gemini",
            "HH IY1 JH EH1 M AH0 N AY2 @嘿Gemini",
            "HH IY1 JH EH1 M IY0 N AY1 @嘿Gemini",
            "h ei JH EH1 M AH0 N AY2 @嘿Gemini",
            "h ei JH EH1 M IY0 N AY1 @嘿Gemini",
            "h ei JH EH1 M AH0 N IY0 @嘿Gemini",
            "h ēi JH EH1 M AH0 N AY2 @嘿Gemini",
            "h ēi JH EH1 M AH0 N AY1 @嘿Gemini",
            "h ēi JH EH1 M IH0 N AY2 @嘿Gemini",
            "h ēi JH EH1 M IY0 N AY1 @嘿Gemini",
            "h ēi JH EH1 M AH0 N IY0 @嘿Gemini",
            "h ēi JH EH1 M IH0 N IY0 @嘿Gemini",
            "h éi JH EH1 M AH0 N AY2 @嘿Gemini",
            "h éi JH EH1 M IY0 N AY1 @嘿Gemini",
            "h éi JH EH1 M AH0 N IY0 @嘿Gemini",
            "h ěi JH EH1 M AH0 N AY2 @嘿Gemini",
            "h ěi JH EH1 M IY0 N AY1 @嘿Gemini",
            "h èi JH EH1 M AH0 N AY2 @嘿Gemini",
            "h èi JH EH1 M AH0 N AY1 @嘿Gemini",
            "h èi JH EH1 M IY0 N AY1 @嘿Gemini",
            "h èi JH EH1 M AH0 N IY0 @嘿Gemini",
            "h ēi j ié m ǐ n ài @嘿Gemini",
            "h éi j ié m ǐ n ài @嘿Gemini",
            "h èi j ié m ǐ n ài @嘿Gemini",
            "h ei j ié m ǐ n ài @嘿Gemini",
            "h ēi j iě m ǐ n ài @嘿Gemini",
            "h ēi j iā m ǐ n ài @嘿Gemini",
            "h ēi j ié m ǐ n ǎi @嘿Gemini"
        ).joinToString("\n", postfix = "\n")
        outKwsDir.resolve("keywords.txt").writeText(keywordsContent, Charsets.UTF_8)
    }
}

val syncGatewayAssets = tasks.register("syncGatewayAssets") {
    inputs.file(gatewaySourceFile)
    inputs.file(localRuntimeSourceFile)
    outputs.dir(generatedGatewayAssetsDir)
    doLast {
        if (!gatewaySourceFile.isFile) {
            throw GradleException("Missing standalone gateway script: ${gatewaySourceFile.absolutePath}")
        }
        val outDir = generatedGatewayAssetsDir.get().asFile
        outDir.mkdirs()
        val bytes = gatewaySourceFile.readBytes()
        outDir.resolve("gateway.js").writeBytes(bytes)
        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        outDir.resolve("gateway.sha256").writeText("$sha256\n", Charsets.UTF_8)

        if (localRuntimeSourceFile.isFile) {
            val lrBytes = localRuntimeSourceFile.readBytes()
            outDir.resolve("local-runtime.js").writeBytes(lrBytes)
            val lrSha = MessageDigest.getInstance("SHA-256")
                .digest(lrBytes)
                .joinToString("") { "%02x".format(it) }
            outDir.resolve("local-runtime.sha256").writeText("$lrSha\n", Charsets.UTF_8)
        }
    }
}

val appVersionName = (project.findProperty("hakimiVersionName") as String?)?.trim().takeUnless { it.isNullOrEmpty() } ?: "1.4.3"
val appVersionCode = (project.findProperty("hakimiVersionCode") as String?)?.trim()?.toIntOrNull() ?: 10403
val defaultUpdateRepo = (project.findProperty("hakimiUpdateRepo") as String?)?.trim().takeUnless { it.isNullOrEmpty() } ?: "cli117/hakimi-remote"

val releaseKeystorePath = System.getenv("HAKIMI_KEYSTORE_PATH")?.trim().orEmpty()
val releaseKeystorePassword = System.getenv("HAKIMI_KEYSTORE_PASSWORD").orEmpty()
val releaseKeyAlias = System.getenv("HAKIMI_KEY_ALIAS")?.trim().orEmpty()
val releaseKeyPassword = System.getenv("HAKIMI_KEY_PASSWORD").orEmpty()
val hasReleaseSigning = releaseKeystorePath.isNotEmpty() &&
    file(releaseKeystorePath).isFile &&
    releaseKeystorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty()

android {
    namespace = "com.hakimi.remote"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hakimi.remote"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "DEFAULT_UPDATE_REPO", "\"$defaultUpdateRepo\"")
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword.ifEmpty { releaseKeystorePassword }
            }
        }
    }

    buildTypes {
        release {
            // Keep R8 disabled so JSch/BouncyCastle reflective algorithm classes stay intact (~9MB APK)
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(generatedGatewayAssetsDir)
            assets.srcDir(generatedKwsAssetsDir)
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/**",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/BCKEY.*"
            )
        }
    }
}

tasks.matching {
    it.name == "preBuild" ||
        (it.name != "syncGatewayAssets" && it.name != "syncKwsModelAssets" && it.name.endsWith("Assets"))
}.configureEach {
    dependsOn(syncGatewayAssets, syncKwsModelAssets)
}

dependencies {
    implementation(files(sherpaAarFile))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.github.mwiede:jsch:0.2.23")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
