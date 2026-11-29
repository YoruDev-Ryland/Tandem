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
        jvmArgs += "-Dtandem.version=${project.version}"
    }
}
