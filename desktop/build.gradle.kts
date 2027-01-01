// The Windows and Linux app.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":ui"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.swing)
    runtimeOnly(libs.slf4j.nop)
}

compose.desktop.application { mainClass = "org.folderworx.desktop.MainKt" }
