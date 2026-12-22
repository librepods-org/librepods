plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "org.librepods.relay"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.librepods.menachemerps"
        minSdk = 33
        targetSdk = 36
        versionCode = providers.gradleProperty("relayCode").orNull?.toInt() ?: 1
        versionName = "relay-${versionCode}"
    }
}

dependencies {
    implementation(project(":updates"))
    testImplementation("junit:junit:4.13.2")
}
