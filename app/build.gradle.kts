plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.applepodcasts.web"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.applepodcasts.web"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Optional: configure signingConfigs.release via keystore.properties
            // or build unsigned and sign with apksigner / Android Studio.
        }
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // Core AndroidX & Lifecycle
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // Material Design 3
    implementation("com.google.android.material:material:1.12.0")

    // WebView enhancements & Chrome Custom Tabs
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.browser:browser:1.8.0")

    // Pull-to-Refresh (exact requested version)
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")

    // Android 12+ Splash Screen API
    implementation("androidx.core:core-splashscreen:1.0.1")

    // MediaSessionCompat & MediaStyle Notification for lock-screen controls
    implementation("androidx.media:media:1.7.0")

    // ConstraintLayout / CoordinatorLayout helpers
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
}
