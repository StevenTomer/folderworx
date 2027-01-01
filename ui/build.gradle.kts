// The screens, the same on Android and on a PC.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    android {
        namespace = "org.folderworx.ui"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        minSdk = 30
    }
    jvm("desktop") { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21 } }

    sourceSets {
        commonMain.dependencies {
            api(project(":core"))
            api(libs.mp.runtime)
            api(libs.mp.ui)
            api(libs.mp.foundation)
            api(libs.mp.material3)
            api(libs.mp.icons)
            api(libs.mp.lifecycle.runtime)
            api(libs.mp.lifecycle.viewmodel)
            api(libs.androidx.datastore.core)
        }
        // Android has this built in.
        getByName("desktopMain").dependencies { api(libs.json) }
    }
}
