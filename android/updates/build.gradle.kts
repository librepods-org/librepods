plugins { alias(libs.plugins.android.library) }
android {
    namespace = "org.librepods.updates"
    compileSdk = 36
    defaultConfig { minSdk = 33 }
}
dependencies {
    api("com.google.android.gms:play-services-wearable:19.0.0")
    implementation("androidx.core:core:1.16.0")
    implementation("androidx.wear:wear-remote-interactions:1.2.0")
    testImplementation("junit:junit:4.13.2")
}
