package com.custom.gmapsbridge.server

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

data class TlsMaterial(
    val sslContext: SSLContext,
    val sha256Fingerprint: String
)

/**
 * Generates and persists a self-signed TLS certificate in app-private storage so `wss://`
 * connections can pin the certificate's SHA-256 fingerprint across restarts.
 */
object TlsCertificateManager {
    private const val KEYSTORE_FILE = "bridge_tls.p12"
    private const val KEY_ALIAS = "gmaps_bridge"
    private val STORE_PASSWORD = "rayneo-gmaps-bridge".toCharArray()

    fun getOrCreate(filesDir: File): TlsMaterial {
        val ksFile = File(filesDir, KEYSTORE_FILE)
        val keyStore = KeyStore.getInstance("PKCS12")

        if (ksFile.exists()) {
            FileInputStream(ksFile).use { fis ->
                keyStore.load(fis, STORE_PASSWORD)
            }
        } else {
            generateAndPersist(ksFile, keyStore)
        }

        val cert = keyStore.getCertificate(KEY_ALIAS) as X509Certificate
        val fingerprint = sha256Hex(cert.encoded)

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, STORE_PASSWORD)

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, SecureRandom())

        return TlsMaterial(sslContext = sslContext, sha256Fingerprint = fingerprint)
    }

    private fun generateAndPersist(ksFile: File, keyStore: KeyStore) {
        val keyGen = KeyPairGenerator.getInstance("RSA")
        keyGen.initialize(2048, SecureRandom())
        val keyPair = keyGen.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 60_000L)
        val notAfter = Date(now + 3650L * 24L * 60L * 60L * 1000L) // 10 years
        val serial = BigInteger(64, SecureRandom()).abs()
        val subject = X500Name("CN=GMaps RayNeo Bridge, O=Local")

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            keyPair.public
        )
        val san = GeneralNames(
            arrayOf(
                GeneralName(GeneralName.dNSName, "localhost"),
                GeneralName(GeneralName.iPAddress, "127.0.0.1")
            )
        )
        builder.addExtension(Extension.subjectAlternativeName, false, san)

        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val certHolder = builder.build(signer)
        val cert: X509Certificate = JcaX509CertificateConverter().getCertificate(certHolder)

        keyStore.load(null, null)
        keyStore.setKeyEntry(KEY_ALIAS, keyPair.private, STORE_PASSWORD, arrayOf(cert))
        FileOutputStream(ksFile).use { fos ->
            keyStore.store(fos, STORE_PASSWORD)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
