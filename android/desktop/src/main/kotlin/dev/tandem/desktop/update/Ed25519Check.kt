package dev.tandem.desktop.update

import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** An Ed25519 signature is always this long; the release's `.sig` is the raw signature (`openssl pkeyutl -sign -rawin`). */
const val ED25519_SIG_BYTES = 64

/** A PEM `PUBLIC KEY` (an Ed25519 SubjectPublicKeyInfo) as a key. */
fun readPublicKey(pem: String): PublicKey {
    val body = pem.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("-----") }.joinToString("")
    return KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(body)))
}

/** The key release AppImages are signed with (its private half is the repository secret LINUX_UPDATE_SIGNING_KEY). */
fun builtInUpdateKey(): PublicKey {
    val pem = object {}.javaClass.getResourceAsStream("/update-key.pub")?.use { String(it.readAllBytes()) }
        ?: throw IllegalStateException("update-key.pub is missing from the app")
    return readPublicKey(pem)
}

/**
 * Checks [signature] over [file]'s bytes with [key] and hashes the same bytes on the way, so what was verified and
 * what was hashed are one read. The lowercase hex SHA-256 when the signature is good, else null (unreadable files
 * throw).
 *
 * The file is read in chunks, but the JDK's Ed25519 keeps the whole message until it verifies (EdDSA hashes it
 * twice), so this holds about the file's size in memory for a moment: ~100 MB for an AppImage.
 */
fun verifyAndHash(file: File, signature: ByteArray, key: PublicKey): String? {
    if (signature.size != ED25519_SIG_BYTES) return null
    val sig = Signature.getInstance("Ed25519").apply { initVerify(key) }
    val sha = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(1 shl 20)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            sig.update(buf, 0, n)
            sha.update(buf, 0, n)
        }
    }
    val good = try { sig.verify(signature) } catch (e: java.security.SignatureException) { false }
    return if (good) sha.digest().joinToString("") { "%02x".format(it) } else null
}

/**
 * `tandem verify <file> <sig>` (not in the usage text; the release workflow runs it on the AppImage it built): prints
 * `OK` and returns 0 when [sig] is a good signature of [file] by [key], else prints `BAD` and returns 1. Why a file
 * couldn't be read goes to [err].
 */
fun verifyCommand(
    file: File,
    sig: File,
    key: PublicKey = builtInUpdateKey(),
    out: (String) -> Unit = ::println,
    err: (String) -> Unit = { System.err.println(it) },
): Int {
    val good = try {
        verifyAndHash(file, sig.readBytes(), key) != null
    } catch (e: IOException) {
        err("tandem verify: can't read ${e.message}")
        false
    }
    out(if (good) "OK" else "BAD")
    return if (good) 0 else 1
}
