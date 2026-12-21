// POSIL client for the Clip Total 3 peripherals (printer, card readers) behind posrelay.
// Pure Kotlin on purpose: no android.* types, so everything runs in host unit tests.
plugins {
    id("com.android.library")
}

android {
    namespace = "cc.iwakura.total3.posil"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig { minSdk = 35 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
