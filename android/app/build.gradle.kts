import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val gatewaySourceFile = rootProject.projectDir.resolve("../gateway/gateway.js").canonicalFile
val localRuntimeSourceFile = rootProject.projectDir.resolve("../gateway/local-runtime.js").canonicalFile
val generatedGatewayAssetsDir = layout.buildDirectory.dir("generated/hakimiAssets")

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

val appVersionName = (project.findProperty("hakimiVersionName") as String?)?.trim().takeUnless { it.isNullOrEmpty() } ?: "1.1.0"
val appVersionCode = (project.findProperty("hakimiVersionCode") as String?)?.trim()?.toIntOrNull() ?: 10100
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

tasks.matching { it.name == "preBuild" || (it.name != "syncGatewayAssets" && it.name.endsWith("Assets")) }.configureEach {
    dependsOn(syncGatewayAssets)
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.github.mwiede:jsch:0.2.23")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
