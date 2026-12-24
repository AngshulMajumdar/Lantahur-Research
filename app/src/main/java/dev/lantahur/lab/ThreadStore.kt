package dev.lantahur.lab

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import java.io.*
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One bounded, local demo thread. Only the encrypted snapshot is stored. */
class ThreadStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "thread.v1"))
    private val random = SecureRandom()
    private val algorithm = "AES/GCM/NoPadding"
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    data class Header(val id: UUID, val biometric: Boolean, val wrap: ByteArray) {
        fun encode(): ByteArray = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use {
                it.writeInt(0x4c544801)
                it.writeLong(id.mostSignificantBits)
                it.writeLong(id.leastSignificantBits)
                it.writeBoolean(biometric)
                it.write(wrap)
            }
        }.toByteArray()
    }
    data class Entry(val mine: Boolean, val text: String, val time: Long, val replyTo: Int = 0, val packetId: String = "", val unverified: Boolean = false)
    class Session(val header: Header, val key: ByteArray, val entries: MutableList<Entry>) : Closeable {
        var peer: ByteArray? = null
            set(value) {
                if (field !== value) field?.fill(0)
                field = value
            }
        override fun close() {
            peer = null
            key.fill(0)
            entries.clear()
        }
    }

    private fun parse(input: DataInputStream): Header {
        check(input.readInt() == 0x4c544801)
        val id = UUID(input.readLong(), input.readLong())
        val bio = input.readBoolean()
        val wrap = ByteArray(if (bio) 60 else 105)
        input.readFully(wrap)
        return Header(id, bio, wrap)
    }

    fun header(): Header? = if (!file.baseFile.exists()) null else file.openRead().use { parse(DataInputStream(it)) }

    private fun bioKey(create: Boolean): SecretKey {
        val name = "dev.lantahur.chat.bio.v1"
        val k = store.getKey(name, null) as? SecretKey ?: run {
            check(create && header() == null)
            val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setInvalidatedByBiometricEnrollment(true)
                .setKeySize(256).build()
            KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
        }
        val info = SecretKeyFactory.getInstance("AES", "AndroidKeyStore").getKeySpec(k, KeyInfo::class.java) as KeyInfo
        check(info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
              info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX)
        return k
    }

    fun prepare(h: Header?): Cipher = Cipher.getInstance(algorithm).apply {
        require(h == null || h.biometric)
        if (h == null) init(Cipher.ENCRYPT_MODE, bioKey(true))
        else init(Cipher.DECRYPT_MODE, bioKey(false), GCMParameterSpec(128, h.wrap, 0, 12))
    }

    fun biometric(h: Header?, authenticated: Cipher): Session {
        val id = h?.id ?: UUID.randomUUID()
        authenticated.updateAAD("v1.bio.$id".toByteArray())
        val key = if (h == null) ByteArray(32).also(random::nextBytes)
            else authenticated.doFinal(h.wrap, 12, 48)
        return try {
            val ready = h ?: Header(id, true, authenticated.iv + authenticated.doFinal(key))
            require(ready.wrap.size == 60)
            session(ready, key, h == null)
        } finally { key.fill(0) }
    }

    fun password(h: Header?, password: CharArray): Session {
        require(h == null || !h.biometric)
        if (h == null) require(password.size >= 10)
        val id = h?.id ?: UUID.randomUUID()
        val ready = h ?: Header(id, false, DeviceVault.create(id, password))
        var result: Session? = null
        DeviceVault.withKey(id, ready.wrap, password) { result = session(ready, it, h == null) }
        return checkNotNull(result)
    }

    // Setup is committed by the activity only while its authentication request is current.
    private fun session(h: Header, key: ByteArray, fresh: Boolean): Session {
        var peer: ByteArray? = null
        val entries = if (fresh) {
            val now = System.currentTimeMillis()
            listOf("Did the prints arrive?", "Just opened the box.", "How does the blue look?",
                "A little darker than the proof.", "Even in daylight?", "Yes. I’ll check the other copy.")
                .mapIndexed { i, s -> Entry(i % 2 == 1, s, now - (6 - i) * 60000L) }.toMutableList()
        } else {
            val raw = file.readFully()
            val aad = h.encode()
            require(raw.size in (aad.size + 28)..2_000_000 && raw.copyOf(aad.size).contentEquals(aad))
            val encrypted = Cipher.getInstance(algorithm)
            encrypted.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, aad.size, 12))
            encrypted.updateAAD(aad)
            val start = aad.size + 12
            val bytes = encrypted.doFinal(raw, start, raw.size - start)
            try {
                // Existing local-only histories begin with a JSON array. Paired histories
                // carry a bounded binary prefix inside the same authenticated envelope.
                var offset = 0
                if (bytes.first() == 0.toByte()) {
                    val input = DataInputStream(ByteArrayInputStream(bytes))
                    require(input.readInt() == 0x00505201)
                    val size = input.readInt()
                    require(size in 1..524288 && size < input.available())
                    offset = 8 + size
                }
                val list = JSONArray(String(bytes, offset, bytes.size - offset, Charsets.UTF_8))
                require(list.length() in 6..200)
                if (offset != 0) peer = bytes.copyOfRange(8, offset)
                MutableList(list.length()) { i ->
                    val row = list.getJSONArray(i)
                    Entry(row.getBoolean(0), row.getString(1), row.getLong(2), row.optInt(3,0),
                        row.optString(4,""), if(row.length()>5) row.getBoolean(5) else false).also {
                        require(it.replyTo in 0..maxOf(0,i-6))
                        require(it.packetId.isEmpty() || it.packetId.matches(Regex("[0-9a-f]{64}")))
                    }
                }
            } finally { bytes.fill(0) }
        }
        return Session(h, key.copyOf(), entries).also { it.peer = peer }
    }

    fun save(s: Session, initial: Boolean) {
        val old = header()
        require(if (initial) old == null else old?.id == s.header.id)
        require(s.entries.size in 6..200)
        val rows = JSONArray()
        s.entries.forEach { rows.put(JSONArray().put(it.mine).put(it.text).put(it.time).put(it.replyTo).put(it.packetId).put(it.unverified)) }
        val json = rows.toString().toByteArray()
        val bytes = s.peer?.let { state ->
            require(state.size in 1..524288)
            try {
                java.nio.ByteBuffer.allocate(8 + state.size + json.size)
                    .putInt(0x00505201).putInt(state.size).put(state).put(json).array()
            } finally { json.fill(0) }
        } ?: json
        val aad = s.header.encode()
        val cipher = Cipher.getInstance(algorithm)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(s.key, "AES"))
        check(cipher.iv.size == 12)
        cipher.updateAAD(aad)
        val enc = try { cipher.doFinal(bytes) } finally { bytes.fill(0) }
        require(enc.size + aad.size + 12 <= 2_000_000)
        val out = file.startWrite()
        try {
            out.write(aad)
            out.write(cipher.iv)
            out.write(enc)
            file.finishWrite(out)
        } catch (e: Throwable) {
            file.failWrite(out)
            throw e
        }
    }
}
