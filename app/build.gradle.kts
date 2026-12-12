plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ro.tastatura.bt"
    compileSdk = 34

    defaultConfig {
        applicationId = "ro.tastatura.bt"
        minSdk = 28          // Android 9+ (API-ul BluetoothHidDevice)
        targetSdk = 34
        versionCode = 25
        versionName = "1.24"
    }
    // Aceeași cheie la fiecare compilare, ca versiunile noi să se instaleze peste cele vechi.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

