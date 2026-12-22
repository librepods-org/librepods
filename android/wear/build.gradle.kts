plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "org.librepods.relay"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.librepods.relay.probe"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "0.1-test"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
