plugins {
    id("com.android.application")
}

android {
    namespace = "cc.lab217.labmaster"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "cc.lab217.labmaster"
        minSdk = 35
        targetSdk = 35
        versionCode = 7
        versionName = "1.5.0"
    }

    // Published lab builds use the standard debug key so anyone can rebuild the same APK.
    // Sign with your own keystore for a store (see README).
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":posil"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
