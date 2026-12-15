plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
}

kotlin { jvmToolchain(21) }

// CI passes the release's version name; a local build is a dev build.
version = System.getenv("TANDEM_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "0.1.0-dev"

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    // The session bus (tray, notifications, systemd user units).
    implementation("com.github.hypfvieh:dbus-java-core:5.2.2")
    implementation("com.github.hypfvieh:dbus-java-transport-native-unixsocket:5.2.2")

    testImplementation(testFixtures(project(":core")))
    testImplementation("junit:junit:4.13.2")
    @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
    testImplementation(compose.desktop.uiTestJUnit4)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
}

tasks.jar {
    manifest { attributes("Implementation-Version" to project.version) }
}

compose.desktop {
    application {
        mainClass = "dev.tandem.desktop.MainKt"
        // Baked into the launcher's config: `--version` prints it, and the updater compares it to the release name.
        jvmArgs += "-Dtandem.version=${project.version}"
        // The updater verifies the whole AppImage in memory (capped at 256 MB); never let a small default starve it.
        jvmArgs += "-Xmx768m"

        // The AppImage (packaging/build-appimage.sh) wraps createReleaseDistributable's app image: bin/Tandem and a
        // jlinked Java 21 runtime with only these modules.
        nativeDistributions {
            packageName = "Tandem"
            // jpackage only takes numbers: 1.2.3-rc1 becomes 1.2.3 here (the app's own version is the full one above).
            packageVersion = project.version.toString().substringBefore('-').substringBefore('+')
            modules(
                "java.instrument",      // suggestRuntimeModules (kotlinx coroutines' agent hooks)
                "java.naming",          // javax.naming (jdk.security.auth needs it too)
                "jdk.crypto.ec",        // TLS with EC keys to GitHub and the server
                "jdk.security.auth",    // dbus-java's UnixSystem (the uid for the session bus)
                "jdk.unsupported",      // sun.misc.Unsafe (Compose, coroutines, okio)
            )
        }
        // No ProGuard: dbus-java and kotlinx.serialization rely on reflection it would strip; size isn't worth that risk.
        buildTypes.release.proguard { isEnabled = false }
    }
}
