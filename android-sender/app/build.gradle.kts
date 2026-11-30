plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val appVersionCodeProp = (project.findProperty("appVersionCode") as String?)?.toIntOrNull()
    ?: System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
    ?: 2

val appCommitProp = (project.findProperty("appCommit") as String?)
    ?: System.getenv("GITHUB_SHA")?.take(7)
    ?: "local"

android {
    namespace = "com.hudcinema.sender"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hudcinema.sender"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCodeProp
        versionName = "1.1.0"

        buildConfigField("String", "BUILD_COMMIT", "\"$appCommitProp\"")
        buildConfigField("String", "GITHUB_REPO", "\"pdellibergoli/Display-cinema\"")
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("hud-cinema-signing.jks")
            storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: "hudcinema2026"
            keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "hudcinema"
            keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: "hudcinema2026"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
