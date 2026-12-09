// Explicitly opt-in, only for the local remote QR lab APK. All standard
// debug/QA/slim/release builds remain byte-for-byte configured as before.
val remoteLabCompactArm64 =
    providers.gradleProperty("remoteLabCompactArm64").orNull == "true"
// APK-only size experiment: compress WebRTC native .so and optionally DEX.
// Preserve default mmap-friendly storage on every normal app build.
val remoteLabCompressNative =
    providers.gradleProperty("remoteLabCompressNative").orNull == "true"
val remoteLabCompressDex =
    providers.gradleProperty("remoteLabCompressDex").orNull == "true"
// CI-only substitution of an x86_64 emulator ABI for otherwise identical
// compact R8/native/DEX packaging settings. Not for user APKs.
val remoteLabSmokeX86Emulator =
    providers.gradleProperty("remoteLabSmokeX86Emulator").orNull == "true"
require(!remoteLabSmokeX86Emulator || remoteLabCompactArm64) {
    "Emulator smoke ABI requires explicitly selected compact debug mode"
}
require(remoteLabCompactArm64 || !(remoteLabCompressNative || remoteLabCompressDex)) {
    "Native/DEX compression is only allowed in the compact ARM64 DEBUG experiment"
}

val remoteWanOrigin = providers.environmentVariable("REMOTE_WAN_ORIGIN").orNull.orEmpty().trimEnd('/')
require(remoteWanOrigin.isEmpty() ||
    Regex("^https://[A-Za-z0-9][A-Za-z0-9.-]*(?::[0-9]{2,5})?$").matches(remoteWanOrigin)) {
    "REMOTE_WAN_ORIGIN must be an explicit HTTPS authority"
}
val pcQrPairingOrigin = providers.environmentVariable("PC_QR_PAIRING_ORIGIN").orNull.orEmpty().trimEnd('/')
require(pcQrPairingOrigin.isEmpty() ||
    Regex("^https://[A-Za-z0-9][A-Za-z0-9.-]*(?::[0-9]{2,5})?$").matches(pcQrPairingOrigin)) {
    "PC_QR_PAIRING_ORIGIN must be an explicit, safe HTTPS authority"
}
val releaseKeystorePath = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull
val releaseKeystorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull

val testAdMobAppId = "ca-app-pub-3940256099942544~3347511713"
val testAdMobBannerId = "ca-app-pub-3940256099942544/9214589741"
val testAdMobInterstitialId = "ca-app-pub-3940256099942544/1033173712"

val productionAdMobAppId = providers.environmentVariable("ADMOB_APP_ID").orNull
val productionAdMobBannerId = providers.environmentVariable("ADMOB_BANNER_ID").orNull
val productionAdMobInterstitialId = providers.environmentVariable("ADMOB_INTERSTITIAL_ID").orNull

val productionAdsConfigured =
    listOf(
        productionAdMobAppId,
        productionAdMobBannerId,
        productionAdMobInterstitialId
    ).all { !it.isNullOrBlank() }

val resolvedAdMobAppId =
    if (productionAdsConfigured) productionAdMobAppId!! else testAdMobAppId
val resolvedAdMobBannerId =
    if (productionAdsConfigured) productionAdMobBannerId!! else testAdMobBannerId
val resolvedAdMobInterstitialId =
    if (productionAdsConfigured) productionAdMobInterstitialId!! else testAdMobInterstitialId

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.riccardopinato.inviaalpc"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.riccardopinato.inviaalpc"
        minSdk = 29
        targetSdk = 36
        versionCode = 58
        versionName = "1.28.14"
        buildConfigField("String", "PC_QR_PAIRING_ORIGIN", "\"$pcQrPairingOrigin\"")
        buildConfigField("String", "REMOTE_WAN_ORIGIN", "\"$remoteWanOrigin\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        manifestPlaceholders["ADMOB_APP_ID"] =
            resolvedAdMobAppId

        buildConfigField(
            "String",
            "ADMOB_APP_ID",
            "\"$resolvedAdMobAppId\""
        )
        buildConfigField(
            "String",
            "ADMOB_BANNER_ID",
            "\"$resolvedAdMobBannerId\""
        )
        buildConfigField(
            "String",
            "ADMOB_INTERSTITIAL_ID",
            "\"$resolvedAdMobInterstitialId\""
        )
        buildConfigField(
            "boolean",
            "ADMOB_PRODUCTION_CONFIGURED",
            productionAdsConfigured.toString()
        )
    }

    signingConfigs {
        val signingReady =
            listOf(
                releaseKeystorePath,
                releaseKeystorePassword,
                releaseKeyAlias,
                releaseKeyPassword
            ).all {
                !it.isNullOrBlank()
            }

        if (signingReady) {
            create("persistentRelease") {
                storeFile =
                    file(
                        releaseKeystorePath!!
                    )
                storePassword =
                    releaseKeystorePassword
                keyAlias =
                    releaseKeyAlias
                keyPassword =
                    releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        debug {
            // The regular debug build stays universal and unminified so the
            // existing x86_64 emulator integration test is unaffected.
            // -PremoteLabCompactArm64=true creates a physical-phone-only
            // optimized arm64 debug APK, not a Play-signed release.
            isMinifyEnabled = remoteLabCompactArm64
            if (remoteLabCompactArm64) {
                isShrinkResources = true
                ndk.abiFilters +=
                    setOf(if (remoteLabSmokeX86Emulator) "x86_64" else "arm64-v8a")
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro"
                )
            }
            manifestPlaceholders["ADMOB_APP_ID"] =
                testAdMobAppId
            buildConfigField(
                "String",
                "ADMOB_APP_ID",
                "\"$testAdMobAppId\""
            )
            buildConfigField(
                "String",
                "ADMOB_BANNER_ID",
                "\"$testAdMobBannerId\""
            )
            buildConfigField(
                "String",
                "ADMOB_INTERSTITIAL_ID",
                "\"$testAdMobInterstitialId\""
            )
            buildConfigField(
                "boolean",
                "ADMOB_PRODUCTION_CONFIGURED",
                "false"
            )
        }

        create("slim") {
            initWith(getByName("debug"))
            isDebuggable = false
            manifestPlaceholders["ADMOB_APP_ID"] =
                testAdMobAppId
            buildConfigField(
                "String",
                "ADMOB_APP_ID",
                "\"$testAdMobAppId\""
            )
            buildConfigField(
                "String",
                "ADMOB_BANNER_ID",
                "\"$testAdMobBannerId\""
            )
            buildConfigField(
                "String",
                "ADMOB_INTERSTITIAL_ID",
                "\"$testAdMobInterstitialId\""
            )
            buildConfigField(
                "boolean",
                "ADMOB_PRODUCTION_CONFIGURED",
                "false"
            )
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }

        release {
            signingConfigs
                .findByName(
                    "persistentRelease"
                )
                ?.let {
                    signingConfig = it
                }

            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        if (remoteLabCompressNative) {
            // extractNativeLibs=true; .so is deflated in the APK and extracted
            // on install. Reduces download bytes but NOT necessarily disk use.
            jniLibs.useLegacyPackaging = true
        }
        if (remoteLabCompressDex) {
            // Disables direct-in-APK mmap for DEX, potentially increasing
            // install/start cost. This must remain experimental until measured.
            dex.useLegacyPackaging = true
        }
        resources.excludes += setOf(
            "/META-INF/AL2.0",
            "/META-INF/LGPL2.1",
            "/META-INF/LICENSE*",
            "/META-INF/NOTICE*"
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.12.4")

    // Lifecycle 2.11 Compose artifacts require compileSdk 37.
    // 2.10.0 keeps this release compatible with stable Android SDK 36.
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")

    // Compose 1.11.x line: compatible with compileSdk 36.
    val composeBom = platform("androidx.compose:compose-bom:2026.06.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")


    // QR camera scanning is used for confirmed, HTTPS-pinned PC-first pairing.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // WebRTC binary remains restricted to debug/staging, never slim/release.
    debugImplementation("io.github.webrtc-sdk:android:150.7871.09")
    implementation("com.google.zxing:core:3.5.4")

    implementation("com.google.android.libraries.ads.mobile.sdk:ads-mobile-sdk:1.5.0")
    implementation("com.google.android.ump:user-messaging-platform:4.0.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
