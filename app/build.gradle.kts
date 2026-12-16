import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Signing release pakai keystore tetap (bukan debug key yang tiap
// run CI dibuat baru). keystore.properties dibuat workflow dari
// GitHub Secrets; kalau file-nya tidak ada (build lokal), release
// dibangun tanpa signing (unsigned).
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

android {
    namespace = "com.masdien.musehub"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.masdien.musehub"
        // minSdk 28 — batas bawah WebView.setDataDirectorySuffix()
        // (audit §1.2/§4); app lama juga minSdk 28. API 26–27 tidak
        // bisa memisahkan data dir WebView per akun, jadi tidak didukung.
        minSdk = 28
        targetSdk = 34
        versionCode = 37
        versionName = "1.0.37"
        // v1.0.37: Psiphon membawa libgojni.so per ABI (~31 MB/ABI).
        // Batasi ke ABI HP modern + emulator x86_64 supaya APK tidak
        // membengkak empat kali lipat; armeabi-v7a dipertahankan
        // untuk HP 32-bit.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        create("release") {
            // storeFile di-resolve dari ROOT project — keystore.properties
            // + release.keystore ditulis workflow di root repo, bukan di app/.
            // Kalau keystore.properties tidak ada (build lokal), semua null
            // → release dibangun tanpa signing (unsigned).
            storeFile = keystoreProperties.getProperty("storeFile")?.let { rootProject.file(it) }
            storePassword = keystoreProperties.getProperty("storePassword")
            keyAlias = keystoreProperties.getProperty("keyAlias")
            keyPassword = keystoreProperties.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            buildConfigField("boolean", "DIAGNOSTIC", "false")
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            // Tahap 1: debugging WebView MATI di semua build.
            // Jangan pernah menyalakannya di build rilis — sesi Muse yang
            // sedang login bisa diinspeksi lewat adb.
            buildConfigField("boolean", "DIAGNOSTIC", "false")
        }
        create("diagnostic") {
            initWith(getByName("release"))
            buildConfigField("boolean", "DIAGNOSTIC", "true")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        // v1.0.37: kompres libgojni.so Psiphon di dalam APK (legacy
        // packaging) — tanpa ini .so disimpan mentah ~31 MB per ABI
        // dan APK membengkak ke ~146 MB.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.5")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.8.0")

    // M1 (PoC native): BouncyCastle untuk X25519 + HKDF + AES-GCM.
    // HANYA dipakai modul core/native — tidak ada dependensi ke UI/WebView.
    implementation("org.bouncycastle:bcprov-jdk18on:1.82")

    // M2 (PoC native): OkHttp untuk REST Muse (auth_check, lease-vm,
    // token). Pin 4.12.0 — jangan naikkan tanpa cek ulang di CI.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // v1.0.36: ProxyController untuk override proxy WebView per
    // proses (fitur proxy ganti lokasi IP). Pin 1.12.1 — versi
    // terakhir yang nyaman dengan compileSdk 34.
    implementation("androidx.webkit:webkit:1.12.1")

    // v1.0.37: tunnel Psiphon resmi (GPL-3.0, lihat NOTICE.md).
    // AAR siap pakai dari repo Maven Psiphon-Labs; pola proxy HTTP
    // lokal resmi (sample TunneledWebView), bukan VpnService.
    implementation("ca.psiphon:psiphontunnel:2.0.44")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // M1: unit test Noise (JUnit 4).
    testImplementation("junit:junit:4.13.2")

    // M2: org.json ASLI untuk unit test JVM. org.json bawaan Android
    // hanya stub di android.jar — di unit test, JSONObject.optString /
    // has / put melempar "Method ... not mocked" (RuntimeException).
    // testImplementation ini menimpa stub HANYA di classpath test;
    // di APK tetap dipakai org.json framework Android.
    testImplementation("org.json:json:20240303")
}
