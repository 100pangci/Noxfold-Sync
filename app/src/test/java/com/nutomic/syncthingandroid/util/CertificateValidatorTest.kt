package com.nutomic.syncthingandroid.util

import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Base64
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test

class CertificateValidatorTest {
    companion object {
        private lateinit var certificate: ByteArray
        private lateinit var privateKey: ByteArray

        private fun pem(kind: String, bytes: ByteArray): ByteArray =
            ("-----BEGIN $kind-----\n" +
                Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(bytes) +
                "\n-----END $kind-----\n").toByteArray()

        @JvmStatic
        @BeforeClass
        fun generateSyntheticKeypair() {
            // Generate credentials only in a temporary directory. No private key is checked in.
            val dir = Files.createTempDirectory("noxfold-cert-test").toFile()
            try {
                val store = File(dir, "test.p12")
                val password = "test-only-password"
                val keytool = File(System.getProperty("java.home"), "bin/keytool")
                val process = ProcessBuilder(
                    keytool.absolutePath, "-genkeypair", "-alias", "fixture", "-keyalg", "RSA",
                    "-keysize", "2048", "-validity", "3650", "-dname", "CN=Noxfold test only",
                    "-storetype", "PKCS12", "-keystore", store.absolutePath,
                    "-storepass", password, "-keypass", password, "-noprompt",
                ).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                check(process.waitFor() == 0) { "keytool failed: $output" }
                val keyStore = KeyStore.getInstance("PKCS12")
                store.inputStream().use { keyStore.load(it, password.toCharArray()) }
                certificate = pem("CERTIFICATE", keyStore.getCertificate("fixture").encoded)
                privateKey = pem("PRIVATE KEY", keyStore.getKey("fixture", password.toCharArray()).encoded)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun validPairAndSwappedSlotsAreAccepted() {
        assertTrue(CertificateValidator.validate(certificate, privateKey, null).canApply)
        assertTrue(CertificateValidator.validate(privateKey, certificate, null).canApply)
        assertEquals(64, requireNotNull(CertificateValidator.leafFingerprint(certificate)).length)
        assertNull(CertificateValidator.leafFingerprint(byteArrayOf(0)))
    }

    @Test
    fun differentAlgorithmAndEncryptedKeyAreRejected() {
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val encryptedHeader = "-----BEGIN ENCRYPTED PRIVATE KEY-----\nAA==\n-----END ENCRYPTED PRIVATE KEY-----".toByteArray()
        for (key in listOf(pem("PRIVATE KEY", other.private.encoded), encryptedHeader)) {
            val result = CertificateValidator.validate(certificate, key, null)
            assertFalse(result.canApply)
            assertEquals(CertificateValidator.Status.FAIL,
                result.checks.single { it.check == CertificateValidator.Check.KEY }.status)
        }
    }

    @Test
    fun malformedPemKeyIsRejected() {
        val bad = "-----BEGIN PRIVATE KEY-----\nnot valid base64!\n-----END PRIVATE KEY-----".toByteArray()
        assertFalse(CertificateValidator.validate(certificate, bad, null).canApply)
    }
}
