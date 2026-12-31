// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.aboutLibraries) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room3) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.chaquopy) apply false
    alias (libs.plugins.protobuf) apply false
//    alias(libs.plugins.hilt) apply false
    id("versioning")
}
