package dev.tandem.desktop

/** The app's version: the launcher's -Dtandem.version, else the jar manifest's, else "dev". */
fun tandemVersion(): String =
    System.getProperty("tandem.version")?.takeIf { it.isNotBlank() }
        ?: object {}.javaClass.`package`?.implementationVersion
        ?: "dev"

fun main() {
    println("Tandem ${tandemVersion()}")
}
