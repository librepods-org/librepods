plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "me.kavishdevar.librepods.privileged"

    compileSdk {
        version = release(36)
    }

    defaultConfig {
        minSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    lint {
        checkDependencies = false
        checkGeneratedSources = false
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.protobuf.kotlin)
}
