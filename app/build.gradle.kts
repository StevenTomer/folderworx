import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.folderworx"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "org.folderworx"
        minSdk = 30
        targetSdk = 37
        versionCode = providers.gradleProperty("folderworx.versionCode").get().toInt()
        versionName = providers.gradleProperty("folderworx.version").get()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true; buildConfig = true }

    // Release signing: the key lives outside the repository, in
    // ~/.android-keys/folderworx-release.properties (or the file named by the Gradle
    // property folderworx.signing). Without it, release builds are left unsigned.
    val signingFile = (findProperty("folderworx.signing") as String?)?.let(::file)
        ?: file("${System.getProperty("user.home")}/.android-keys/folderworx-release.properties")
    val signing = Properties().apply {
        if (signingFile.exists()) signingFile.inputStream().use(::load)
    }
    signingConfigs {
        if (signing.isNotEmpty()) {
            create("release") {
                storeFile = file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    packaging {
        resources.excludes += listOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
    lint { abortOnError = true }
}

dependencies {
    implementation(project(":ui"))
    implementation(platform(libs.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.smbj)
    implementation(libs.dcerpc)
    implementation(libs.sshj)
    implementation(libs.commons.net)
    implementation(libs.okhttp)
    implementation(libs.bcprov)
    implementation(libs.bcpkix)
    implementation(libs.libarchive)
    implementation(libs.sora.editor)
    implementation(libs.chardet)
    runtimeOnly(libs.slf4j.nop)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
    // Android has this built in, but only on devices.
    testImplementation(libs.json)
    testImplementation(libs.mockwebserver)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
