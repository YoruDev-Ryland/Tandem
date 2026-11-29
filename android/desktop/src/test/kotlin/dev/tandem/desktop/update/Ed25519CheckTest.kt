package dev.tandem.desktop.update

import dev.tandem.desktop.Command
import dev.tandem.desktop.parseCommand
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The signature check, the built-in key, and `tandem verify`, with a throwaway key pair (never the real private key). */
class Ed25519CheckTest {
    private lateinit var dir: File
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    @Before fun setUp() { dir = Files.createTempDirectory("tandem-sig").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun sign(bytes: ByteArray) = Signature.getInstance("Ed25519").apply { initSign(keys.private); update(bytes) }.sign()

    private fun pem() = "-----BEGIN PUBLIC KEY-----\n" +
        Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.public.encoded) + "\n-----END PUBLIC KEY-----\n"

    @Test fun `the built-in key loads`() {
        val k = builtInUpdateKey()
        assertEquals("EdDSA", k.algorithm)
        assertEquals(44, k.encoded.size)   // an Ed25519 SubjectPublicKeyInfo
    }

    @Test fun `a pem public key reads back`() {
        assertEquals(keys.public, readPublicKey(pem()))
    }

    @Test fun `a good signature passes and gives the file's sha256 in the same pass`() {
        val bytes = ByteArray(2_000_000) { (it % 253).toByte() }   // more than one read buffer
        val f = File(dir, "a").apply { writeBytes(bytes) }
        val sha = verifyAndHash(f, sign(bytes), keys.public)
        assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, sha)
    }

    @Test fun `a wrong, short or empty signature fails`() {
        val f = File(dir, "a").apply { writeText("hello") }
        assertNull(verifyAndHash(f, sign("hellO".toByteArray()), keys.public))
        assertNull(verifyAndHash(f, ByteArray(10), keys.public))
        assertNull(verifyAndHash(f, ByteArray(0), keys.public))
        assertNull(verifyAndHash(f, ByteArray(64), keys.public))
    }

    @Test fun `verify prints OK or BAD`() {
        val f = File(dir, "Tandem-x86_64.AppImage").apply { writeText("appimage") }
        val good = File(dir, "good.sig").apply { writeBytes(sign("appimage".toByteArray())) }
        val bad = File(dir, "bad.sig").apply { writeBytes(sign("other".toByteArray())) }
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        assertEquals(0, verifyCommand(f, good, keys.public, { out += it }, { err += it }))
        assertEquals(1, verifyCommand(f, bad, keys.public, { out += it }, { err += it }))
        assertEquals(1, verifyCommand(File(dir, "missing"), good, keys.public, { out += it }, { err += it }))
        assertEquals(listOf("OK", "BAD", "BAD"), out)
        assertTrue(err.toString(), err.single().contains("missing"))
    }

    @Test fun `the verify subcommand is on the command line`() {
        assertEquals(Command.Verify(File("a.AppImage"), File("a.sig")), parseCommand(listOf("verify", "a.AppImage", "a.sig")))
        assertTrue(parseCommand(listOf("verify", "a.AppImage")) is Command.Usage)
    }
}
