// Windows version: Compose Desktop UI; video decoded by FFmpeg packed inside the app (JavaCV, LGPL build) — nothing to install.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
// Our own event icons: the SAME files the TV uses (Android vector XML, which Compose desktop can draw).
sourceSets["main"].resources { srcDir("../app/src/main/res/drawable"); include("ic_ev_*.xml", "ic_dock_*.xml", "ic_tile_*.xml") }

compose.desktop {
    application {
        mainClass = "za.munnik.tapoatv.DesktopKt"
        // `gradlew :desktop:createDistributable` → build/compose/binaries/main/app/TapoATV/TapoATV.exe, with its own Java inside.
        nativeDistributions {
            packageName = "TapoATV"
            packageVersion = "1.0.0"
            includeAllModules = true // shortcut: ~+50 MB vs picking modules by hand (prefs, desktop, net…); trim when size matters
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    // Android's own org.json (same code the TV runs): the H500's detection list repeats the key "alarm_type", which Android
    // accepts (last one wins) but org.json:json rejects ("Duplicate key") — that broke event icons + red frames on the PC.
    implementation("com.vaadin.external.google:android-json:0.0.20131108.vaadin1")
    // Only FFmpegFrameGrabber is used: javacv without its OpenCV/camera extras, FFmpeg natives for 64-bit Windows only.
    implementation("org.bytedeco:javacv:1.5.10") { isTransitive = false }
    implementation("org.bytedeco:javacpp:1.5.10")
    implementation("org.bytedeco:javacpp:1.5.10:windows-x86_64")
    implementation("org.bytedeco:ffmpeg:6.1.1-1.5.10")
    implementation("org.bytedeco:ffmpeg:6.1.1-1.5.10:windows-x86_64")
    testImplementation("junit:junit:4.13.2")
}
