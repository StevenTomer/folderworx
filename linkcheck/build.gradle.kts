// A small program that finds out whether this computer can reach FolderWorX on a phone.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin { jvmToolchain(21) }

// The phone's own code, as it is, so that the check talks exactly as the app does.
val shared = tasks.register<Sync>("shared") {
    from("../core/src/main/kotlin") {
        include("org/folderworx/link/Channel.kt", "org/folderworx/link/Peer.kt", "org/folderworx/link/Secure.kt")
        include("org/folderworx/vfs/FileSystem.kt", "org/folderworx/vfs/Location.kt")
    }
    into(layout.buildDirectory.dir("shared"))
}
sourceSets.main { kotlin.srcDir(shared) }

dependencies {
    implementation(libs.jna)
    implementation(libs.dbus)
    implementation(libs.dbus.junixsocket)
    implementation(libs.bcprov)
    implementation(libs.bcpkix)
    runtimeOnly(libs.slf4j.nop)
}

application { mainClass = "org.folderworx.check.MainKt" }

// For trying it out between two virtual machines, see src/test.
val testJar = tasks.register<Jar>("testJar") { archiveClassifier = "test"; from(sourceSets.test.get().output) }
tasks.register<Sync>("trial") {
    from(configurations.runtimeClasspath, tasks.jar, testJar)
    into(layout.buildDirectory.dir("trial"))
}
