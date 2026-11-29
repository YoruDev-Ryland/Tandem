package dev.tandem.desktop.service

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

internal val desktopJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** [file] decoded, or null when it is missing or unreadable (a broken settings file must not stop the service). */
internal fun <T> readJson(file: File, ser: KSerializer<T>): T? =
    runCatching { if (file.exists()) desktopJson.decodeFromString(ser, file.readText()) else null }.getOrNull()

/** Writes [v] to [file] through a temp file and an atomic rename. */
internal fun <T> writeJsonAtomic(file: File, ser: KSerializer<T>, v: T) =
    writeAtomic(file, desktopJson.encodeToString(ser, v).toByteArray(), private = false)

/**
 * Writes [bytes] to [file] through `<file>.tmp` and an atomic rename. With [private] the temp file is created with
 * mode 0600 (owner read/write) in the same call, so the content is never readable by others, not even briefly.
 */
internal fun writeAtomic(file: File, bytes: ByteArray, private: Boolean) {
    val dir = file.absoluteFile.parentFile
    ensureDir(dir)
    val tmp = File(dir, "${file.name}.tmp").toPath()
    Files.deleteIfExists(tmp)
    if (private) Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    else Files.createFile(tmp)
    Files.newOutputStream(tmp).use { it.write(bytes); it.flush() }
    Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

/** Creates [dir] (owner-only, 0700, when it is new) and its parents. */
internal fun ensureDir(dir: File) {
    if (dir.isDirectory) return
    dir.absoluteFile.parentFile?.mkdirs()
    runCatching { Files.createDirectory(dir.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))) }
    dir.mkdirs()
}

/**
 * The device key, in its own file with mode 0600. state.json holds only [keyId] in its place, so the sign-in, sign-out
 * and revoked bookkeeping of the shared StateStore works unchanged while the secret never lands in a 0644 file.
 */
internal class KeyFile(private val file: File) {
    fun read(): String? = runCatching { file.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    fun write(key: String) = writeAtomic(file, key.toByteArray(), private = true)
    fun delete() { file.delete() }
}

/** What state.json records for [key]: a fingerprint, never the key itself. */
internal fun keyId(key: String): String =
    "sha256:" + MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
