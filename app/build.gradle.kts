plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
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
        versionCode = 1
        versionName = "1.0.0-tahap1"
    }

    buildTypes {
        release {
            minifyEnabled = false
            buildConfigField("boolean", "DIAGNOSTIC", "false")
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
        diagnostic {
            initWith(buildTypes.release)
            buildConfigField("boolean", "DIAGNOSTIC", "true")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.7.5"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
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

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
