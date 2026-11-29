import java.util.Properties

plugins {
    id("com.android.application")
}

// 签名凭据从 local.properties（不入库）或环境变量读取，避免明文密钥泄露。
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val releaseKeystore = localProps.getProperty("release.keystore") ?: System.getenv("RELEASE_KEYSTORE")
val releaseStorePass = localProps.getProperty("release.keystore.password") ?: System.getenv("RELEASE_STORE_PASSWORD")
val releaseKeyAlias = localProps.getProperty("release.key.alias") ?: System.getenv("RELEASE_KEY_ALIAS")
val releaseKeyPass = localProps.getProperty("release.key.password") ?: System.getenv("RELEASE_KEY_PASSWORD")

android {
    namespace = "com.weihe.unlockrotation"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.weihe.unlockrotation"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "1.5"
    }

    signingConfigs {
        if (releaseKeystore != null && releaseStorePass != null && releaseKeyPass != null) {
            create("release") {
                storeFile = rootProject.file(releaseKeystore)
                storePassword = releaseStorePass
                keyAlias = releaseKeyAlias ?: "unlockrotation"
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (signingConfigs.findByName("release") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            merges += "META-INF/xposed/*"
        }
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
}

// libxposed:service:102.0.0 的 aar-metadata 标记了 minCompileSdk=37，但实际仅依赖 API 26
tasks.matching { it.name.startsWith("check") && it.name.endsWith("AarMetadata") }.configureEach {
    enabled = false
}
