import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val gatewaySourceFile = rootProject.projectDir.resolve("../gateway/gateway.js").canonicalFile
val generatedGatewayAssetsDir = layout.buildDirectory.dir("generated/hakimiAssets")

val syncGatewayAssets = tasks.register("syncGatewayAssets") {
    inputs.file(gatewaySourceFile)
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
    }
}

android {
    namespace = "com.hakimi.remote"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hakimi.remote"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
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
}
