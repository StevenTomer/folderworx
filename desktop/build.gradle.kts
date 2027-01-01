// The Windows and Linux app.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":ui"))
    implementation(libs.mp.ui)
    implementation(libs.mp.foundation)
    implementation(libs.mp.material3)
    implementation(libs.jna)
    implementation(libs.jmdns)
    implementation(libs.bcpkix)
    implementation(libs.dbus)
    implementation(libs.dbus.junixsocket)
    testImplementation(libs.junit)
    implementation(libs.kotlinx.coroutines.swing)
    runtimeOnly(libs.slf4j.nop)
}

compose.desktop.application {
    mainClass = "org.folderworx.desktop.MainKt"
    nativeDistributions {
        packageName = "folderworx"
        // What the build can't see for itself: encryption for servers, and certificates and sign-ins on Linux.
        modules("java.naming", "java.security.jgss", "java.management", "jdk.crypto.ec", "jdk.security.auth", "jdk.unsupported", "jdk.zipfs", "jdk.accessibility", "jdk.charsets", "jdk.localedata")
    }
}

// Tests never put anything on a screen, and never touch the clipboard of whoever runs them.
tasks.test { systemProperty("java.awt.headless", "true"); environment.remove("DISPLAY"); environment.remove("WAYLAND_DISPLAY"); maxHeapSize = "1g"; maxParallelForks = 3 }
