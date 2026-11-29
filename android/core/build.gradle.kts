plugins {
    `java-test-fixtures`
    kotlin("jvm")
    kotlin("plugin.serialization")
}

kotlin { jvmToolchain(21) }

dependencies {
    api("com.squareup.okhttp3:okhttp:5.5.1")
    api("com.squareup.okhttp3:okhttp-sse:5.5.1")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")

    // src/testFixtures: test helpers shared with :app's and :desktop's tests (FakeApi, releaseJson).
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
}
