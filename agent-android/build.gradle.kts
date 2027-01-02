import java.io.File
import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePath = System.getenv("KEYSTORE_PATH")?.takeIf(String::isNotBlank)
val keystoreBase64 = System.getenv("KEYSTORE_BASE64")?.takeIf(String::isNotBlank)
val hasReleaseKeystore = keystorePath != null || keystoreBase64 != null
val versionCodeProperty = providers.gradleProperty("VERSION_CODE")
val appVersionCode = versionCodeProperty.orNull?.toIntOrNull()
    ?: if (versionCodeProperty.isPresent) {
        error("VERSION_CODE must be a positive integer.")
    } else {
        1
    }
require(appVersionCode > 0) { "VERSION_CODE must be a positive integer." }
val releaseKeystoreFile = when {
    keystorePath != null -> File(keystorePath)
    keystoreBase64 != null -> {
        val decodedKeystore = Base64.getDecoder().decode(keystoreBase64)
        require(decodedKeystore.isNotEmpty()) { "KEYSTORE_BASE64 decoded to an empty file." }
        File(layout.buildDirectory.dir("release-signing").get().asFile, "release.jks").apply {
            parentFile.mkdirs()
            writeBytes(decodedKeystore)
        }
    }
    else -> null
}

if (!hasReleaseKeystore) {
    logger.warn(
        "No release keystore configured; release artifacts will be debug-signed and " +
            "cannot upgrade an APK signed with a different key."
    )
}

android {
    namespace = "io.hydralink.agent"
    compileSdk = 35

    val googleWebClientId = System.getenv("GOOGLE_WEB_CLIENT_ID").orEmpty()
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "io.hydralink.agent"
        minSdk = 26
        targetSdk = 34
        versionCode = appVersionCode
        versionName = "1.0.$appVersionCode"
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
    }

    signingConfigs {
        create("release") {
            if (hasReleaseKeystore) {
                storeFile = requireNotNull(releaseKeystoreFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf(String::isNotBlank)
                    ?: error("KEYSTORE_PASSWORD is required when a release keystore is configured.")
                keyAlias = System.getenv("KEY_ALIAS")?.takeIf(String::isNotBlank)
                    ?: error("KEY_ALIAS is required when a release keystore is configured.")
                keyPassword = System.getenv("KEY_PASSWORD")?.takeIf(String::isNotBlank)
                    ?: error("KEY_PASSWORD is required when a release keystore is configured.")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName(
                if (hasReleaseKeystore) "release" else "debug"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":sdk:android"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
}
