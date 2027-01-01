package dev.lantahur.lab

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Version 1 device envelope. Call off the UI thread. No recovery or fallback key. */
object DeviceVault {
    private const val STORE = "AndroidKeyStore"
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val HEADER_BYTES = 105 // version + outer IV + salt + inner IV + key + two tags
    private val rng = SecureRandom()
    private fun alias(id: UUID) = "dev.lantahur.archive.v1.$id"
    private fun store() = KeyStore.getInstance(STORE).apply { load(null) }
    private fun checked(key: SecretKey): SecretKey {
        val info = SecretKeyFactory.getInstance("AES", STORE)
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo
        val hardware = info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
            info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
        if (!hardware) throw GeneralSecurityException("Hardware-backed key required")
        return key
    }
    private fun createKey(id: UUID): SecretKey {
        val name = alias(id)
        if (store().containsAlias(name)) throw GeneralSecurityException("Refusing key replacement")
        val spec = KeyGenParameterSpec.Builder(name,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        return checked(KeyGenerator.getInstance("AES", STORE).apply { init(spec) }.generateKey())
    }

    // v1 fixes the KDF parameters. Never take memory or iteration counts from untrusted input.
    private fun passwordKey(password: CharArray, salt: ByteArray): SecretKey {
        require(password.isNotEmpty())
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13).withSalt(salt)
            .withMemoryAsKB(65536).withIterations(3).withParallelism(1).build()
        val bytes = ByteArray(32)
        return try {
            Argon2BytesGenerator().apply { init(params) }.generateBytes(password, bytes)
            SecretKeySpec(bytes, "AES")
        } finally { bytes.fill(0) }
    }

    private fun seal(key: SecretKey, context: String, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(context.toByteArray())
        check(cipher.iv.size == 12)
        return cipher.iv + cipher.doFinal(data)
    }

    private fun open(key: SecretKey, context: String, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(context.toByteArray())
        return cipher.doFinal(data, 12, data.size - 12)
    }

    private fun wrap(id: UUID, device: SecretKey, password: CharArray, secret: ByteArray): ByteArray {
        val salt = ByteArray(16).also(rng::nextBytes)
        val inside = salt + seal(passwordKey(password, salt), "v1.password.$id", secret)
        return try {
            (byteArrayOf(1) + seal(device, "v1.device.$id", inside)).also { check(it.size == HEADER_BYTES) }
        } finally { inside.fill(0) }
    }

    @Synchronized fun create(id: UUID, password: CharArray): ByteArray {
        require(password.isNotEmpty())
        val secret = ByteArray(32).also(rng::nextBytes)
        return try { wrap(id, createKey(id), password, secret) } finally { secret.fill(0) }
    }

    // The caller owns and must clear password. Use secret synchronously, never retain a copy.
    fun withKey(id: UUID, header: ByteArray, password: CharArray, use: (ByteArray) -> Unit) {
        if (header.size != HEADER_BYTES || header[0].toInt() != 1)
            throw GeneralSecurityException("Invalid vault header")
        val device = store().getKey(alias(id), null) as? SecretKey
            ?: throw GeneralSecurityException("Original installation key unavailable")
        val inner = open(checked(device), "v1.device.$id", header.copyOfRange(1, header.size))
        try {
            val kek = passwordKey(password, inner.copyOfRange(0,16))
            val secret = open(kek, "v1.password.$id", inner.copyOfRange(16, inner.size))
            try { use(secret) } finally { secret.fill(0) }
        } finally { inner.fill(0) }
    }
}
