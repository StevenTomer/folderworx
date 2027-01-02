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

// Notes for compilers, of no use in a finished program.
configurations.runtimeClasspath {
    exclude("org.eclipse.jdt", "org.eclipse.jdt.annotation")
    exclude("com.google.code.findbugs", "jsr305")
    exclude("com.google.errorprone", "error_prone_annotations")
    exclude("com.google.j2objc", "j2objc-annotations")
    exclude("org.checkerframework", "checker-qual")
}

compose.desktop.application {
    mainClass = "org.folderworx.desktop.MainKt"
    // Packages are made with a Java that runs on every distribution, see packaging/linux.sh.
    providers.gradleProperty("folderworx.jdk").orNull?.let { javaHome = it }
    jvmArgs("-Dfolderworx.version=${providers.gradleProperty("folderworx.version").get()}", "--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED")
    nativeDistributions {
        packageName = "folderworx"
        packageVersion = providers.gradleProperty("folderworx.version").get()
        // The libarchive that packaging/linux.sh builds.
        appResourcesRootDir = rootProject.layout.projectDirectory.dir("build/native")
        // What the build can't see for itself: encryption for servers, and certificates and sign-ins on Linux.
        modules("java.naming", "java.security.jgss", "java.management", "jdk.crypto.ec", "jdk.security.auth", "jdk.unsupported", "jdk.zipfs", "jdk.accessibility", "jdk.charsets", "jdk.localedata")
    }
}

// Tests never put anything on a screen, and never touch the clipboard of whoever runs them.
tasks.test { providers.gradleProperty("testHome").orNull?.let { systemProperty("user.home", it) }; testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }; systemProperty("java.awt.headless", "true"); systemProperty("compose.application.resources.dir", rootProject.file(if (System.getProperty("os.name").startsWith("Windows")) "build/native/windows-x64" else "build/native/linux-x64").path); providers.environmentVariable("FWX_TEST_SERVERS").orNull?.let { environment("FWX_TEST_SERVERS", it) }; environment.remove("DISPLAY"); environment.remove("WAYLAND_DISPLAY"); maxHeapSize = "1g"; maxParallelForks = 3 }

// With its parts for all systems, for packaging/windows.sh.
tasks.register<Sync>("drawingLibrary") {
    from(configurations.runtimeClasspath.map { c -> c.filter { it.name.startsWith("skiko-awt-runtime-all") } })
    into(layout.buildDirectory.dir("drawing"))
}
