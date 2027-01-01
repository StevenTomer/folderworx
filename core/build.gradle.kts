// Everything that is the same on Android and on a PC, and has nothing to do with the screen.
plugins { alias(libs.plugins.kotlin.jvm) }

kotlin {
    jvmToolchain(21)
    compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 }
}
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.smbj)
    api(libs.dcerpc)
    api(libs.sshj)
    api(libs.commons.net)
    api(libs.okhttp)
    api(libs.bcprov)
    api(libs.bcpkix)
    api(libs.chardet)
    // Android has this built in.
    compileOnly(libs.json)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.mockwebserver)
}

// Most of the time goes into waiting for the network, so classes run side by side.
tasks.test { maxParallelForks = 4 }
