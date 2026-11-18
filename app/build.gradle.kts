plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Firebase App Distribution, for sending builds to testers. app/google-services.json is not
// committed (it is in .gitignore), so the project still builds without it; the upload tasks
// simply don't exist then.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.appdistribution")
}

android {
    namespace = "com.hcbc.greyout"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hcbc.greyout"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "0.4-demo"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Demo app: sign release with the debug key so it installs anywhere.
            signingConfig = signingConfigs.getByName("debug")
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
    // Lets the app talk to the phone's own adb daemon over Wireless debugging, so testers
    // can do the one-time setup without a computer. See AdbSetup.kt.
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    // Builds the self-signed certificate that adb pairing needs.
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")
    // TLS 1.3 with exported keying material, required for adb pairing.
    implementation("org.conscrypt:conscrypt-android:2.5.3")
}
