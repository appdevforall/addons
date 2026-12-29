package com.appdevforall.keygen.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileInputStream
import java.security.KeyStore
import java.security.cert.X509Certificate

class KeystoreGeneratorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `generated keystore loads with standard JDK PKCS12 provider`() {
        val config = KeystoreConfig(
            keystoreName = "release.jks",
            keystorePassword = "TestPass123".toCharArray(),
            keyAlias = "release",
            keyPassword = "TestPass123".toCharArray(),
            certificateName = "CoGoTest",
            organizationalUnit = "QA",
            organization = "ADFA",
            city = "Austin",
            state = "TX",
            country = "US"
        )

        val result = KeystoreGenerator.generateKeystore(config, tempFolder.root)
        assertTrue("Expected Success but got $result", result is KeystoreGenerationResult.Success)
        val keystoreFile = (result as KeystoreGenerationResult.Success).keystoreFile
        assertTrue(keystoreFile.exists())

        // Load using SunJSSE/SunJCE PKCS12 (no BC provider) — matching AGP's PackageAndroidArtifact
        val jdkStore = KeyStore.getInstance("PKCS12", "SunJSSE")
        FileInputStream(keystoreFile).use { fis ->
            jdkStore.load(fis, config.keystorePassword)
        }

        assertTrue(jdkStore.containsAlias("release"))
        val privateKey = jdkStore.getKey("release", config.keyPassword)
        assertNotNull(privateKey)
        val cert = jdkStore.getCertificate("release") as X509Certificate
        assertTrue(cert.subjectX500Principal.name.contains("CN=CoGoTest"))
        assertTrue(cert.subjectX500Principal.name.contains("O=ADFA"))
        assertTrue(cert.subjectX500Principal.name.contains("C=US"))
    }

    @Test
    fun `unequal keystore and key passwords are rejected before generation`() {
        val config = KeystoreConfig(
            keystoreName = "release.jks",
            keystorePassword = "StorePass123".toCharArray(),
            keyAlias = "release",
            keyPassword = "KeyPass123".toCharArray(),
            certificateName = "CoGoTest",
            organizationalUnit = "QA",
            organization = "ADFA",
            city = "Austin",
            state = "TX",
            country = "US"
        )

        val errors = KeystoreGenerator.validateConfig(config)
        assertTrue(
            "Expected password mismatch validation error, got $errors",
            errors.any { it.contains("match", ignoreCase = true) }
        )

        val result = KeystoreGenerator.generateKeystore(config, tempFolder.root)
        assertTrue("Expected Error for unequal passwords, got $result", result is KeystoreGenerationResult.Error)
        assertFalse(
            "Keystore file should not be created when passwords differ",
            tempFolder.root.resolve("release.jks").exists()
        )
    }

    @Test
    fun `non-ASCII keystore or key passwords are rejected before generation`() {
        val base = KeystoreConfig(
            keystoreName = "release.jks",
            keystorePassword = "pässword123".toCharArray(),
            keyAlias = "release",
            keyPassword = "pässword123".toCharArray(),
            certificateName = "CoGoTest",
            organizationalUnit = "QA",
            organization = "ADFA",
            city = "Austin",
            state = "TX",
            country = "US"
        )

        val bothErrors = KeystoreGenerator.validateConfig(base)
        assertTrue(
            "Expected keystore ASCII error, got $bothErrors",
            bothErrors.any { it.contains("Keystore password") && it.contains("ASCII") }
        )
        assertTrue(
            "Expected key ASCII error, got $bothErrors",
            bothErrors.any { it.contains("Key password") && it.contains("ASCII") }
        )

        val storeOnlyErrors = KeystoreGenerator.validateConfig(base.copy(keyPassword = "TestPass123".toCharArray()))
        assertTrue(
            "Expected keystore ASCII error, got $storeOnlyErrors",
            storeOnlyErrors.any { it.contains("Keystore password") && it.contains("ASCII") }
        )

        val keyOnlyErrors = KeystoreGenerator.validateConfig(base.copy(keystorePassword = "TestPass123".toCharArray()))
        assertTrue(
            "Expected key ASCII error, got $keyOnlyErrors",
            keyOnlyErrors.any { it.contains("Key password") && it.contains("ASCII") }
        )

        val result = KeystoreGenerator.generateKeystore(base, tempFolder.root)
        assertTrue("Expected Error for non-ASCII passwords, got $result", result is KeystoreGenerationResult.Error)
        assertFalse(
            "Keystore file should not be created for non-ASCII passwords",
            tempFolder.root.resolve("release.jks").exists()
        )
    }

    @Test
    fun `validateConfig accepts jks keystore and p12 extensions`() {
        val base = KeystoreConfig(
            keystoreName = "release.p12",
            keystorePassword = "password123".toCharArray(),
            keyAlias = "release",
            keyPassword = "password123".toCharArray(),
            certificateName = "Test",
            organizationalUnit = null,
            organization = null,
            city = null,
            state = null,
            country = "US"
        )
        assertEquals(emptyList<String>(), KeystoreGenerator.validateConfig(base))
        assertEquals(emptyList<String>(), KeystoreGenerator.validateConfig(base.copy(keystoreName = "release.jks")))
        assertEquals(emptyList<String>(), KeystoreGenerator.validateConfig(base.copy(keystoreName = "release.keystore")))
    }
}
