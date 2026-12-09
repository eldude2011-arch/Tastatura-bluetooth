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
        versionCode = 24
        versionName = "1.23"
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

dependencies {
    // Recunoaștere text pe telefon (fără internet), pentru adresa Bluetooth din captura de ecran
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
