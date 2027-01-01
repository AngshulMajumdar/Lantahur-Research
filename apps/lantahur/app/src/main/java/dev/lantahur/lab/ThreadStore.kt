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

/** One encrypted history per local contact. Only the encrypted snapshot is stored. */
class ThreadStore(context: Context, private val contact: ContactId = ContactId.legacy) {
    private val file = AtomicFile(File(context.noBackupFilesDir, contact.scoped("thread.v1")))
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
    data class Entry(val mine: Boolean, val text: String, val time: Long, val replyTo: Int = 0, val packetId: String = "", val unverified: Boolean = false, val media:String = "",val author:String="")
    class Session(val header: Header, val key: ByteArray, val entries: MutableList<Entry>) : Closeable {
        // Encrypted receipt digests let us ignore redelivery after local deletion.
        val discarded=linkedSetOf<String>()
        var operation=""
        var removedIndex=0
        var hideChat=false
        var purge=emptyList<String>()
        var peer: ByteArray? = null
            set(value) {
                if (field !== value) field?.fill(0)
                field = value
            }
        override fun close() {
            peer = null
            key.fill(0)
            entries.clear(); discarded.clear(); purge=emptyList()
        }
    }

    private fun parse(input: DataInputStream): Header {
        check(input.readInt() == 0x4c544801)
        val id = UUID(input.readLong(), input.readLong())
        contact.checkHeader(id)
        val bio = input.readBoolean()
        val wrap = ByteArray(if (bio) 60 else 105)
        input.readFully(wrap)
        return Header(id, bio, wrap)
    }

    fun header(): Header? = if (!file.baseFile.exists()) null else file.openRead().use { parse(DataInputStream(it)) }

    private fun bioKey(create: Boolean): SecretKey {
        val name = contact.scoped(if(create || store.containsAlias(contact.scoped("dev.lantahur.chat.device.v2")))
            "dev.lantahur.chat.device.v2" else "dev.lantahur.chat.bio.v1")
        val k = store.getKey(name, null) as? SecretKey ?: run {
            check(create && header() == null)
            val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .setKeySize(256).build()
            KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
        }
        val info = SecretKeyFactory.getInstance("AES", "AndroidKeyStore").getKeySpec(k, KeyInfo::class.java) as KeyInfo
        check(info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
              info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX)
        return k
    }

    // Old keys retain the authentication policy Android assigned when they were made.
    fun acceptsDeviceLock(h:Header?) = h==null || store.containsAlias(contact.scoped("dev.lantahur.chat.device.v2"))

    fun prepare(h: Header?): Cipher = Cipher.getInstance(algorithm).apply {
        require(h == null || h.biometric)
        if (h == null) init(Cipher.ENCRYPT_MODE, bioKey(true))
        else init(Cipher.DECRYPT_MODE, bioKey(false), GCMParameterSpec(128, h.wrap, 0, 12))
    }

    fun biometric(h: Header?, authenticated: Cipher): Session {
        val id = h?.id ?: contact.headerId()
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
        val id = h?.id ?: contact.headerId()
        val ready = h ?: Header(id, false, DeviceVault.create(id, password))
        var result: Session? = null
        DeviceVault.withKey(id, ready.wrap, password) { result = session(ready, it, h == null) }
        return checkNotNull(result)
    }

    // Setup is committed by the activity only while its authentication request is current.
    private fun session(h: Header, key: ByteArray, fresh: Boolean): Session {
        contact.checkHeader(h.id)
        var peer: ByteArray? = null
        var metadata:JSONArray?=null
        val entries = if (fresh) {
            val now = System.currentTimeMillis()
            listOf("Did the prints arrive?", "Just opened the box.", "How does the blue look?",
                "A little darker than the proof.", "Even in daylight?", "Yes. I’ll check the other copy.")
                .mapIndexed { i, s -> Entry(i % 2 == 1, s, now - (6 - i) * 60000L) }.toMutableList()
        } else {
            val raw = file.readFully()
            val aad = h.encode()
            require(raw.size in (aad.size + 28)..32_000_000 && raw.copyOf(aad.size).contentEquals(aad))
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
                    require(size in 1..2621440 && size < input.available())
                    offset = 8 + size
                }
                val list = JSONArray(String(bytes, offset, bytes.size - offset, Charsets.UTF_8))
                require(list.length() in 6..(Temporal.LIMIT+6))
                if (offset != 0) peer = bytes.copyOfRange(8, offset)
                MutableList(list.length()) { i ->
                    val row = list.getJSONArray(i)
                    if(i==0)metadata=row.optJSONArray(8)
                    Entry(row.getBoolean(0), row.getString(1), row.getLong(2), row.optInt(3,0),
                        row.optString(4,""), if(row.length()>5) row.getBoolean(5) else false,row.optString(6,""),row.optString(7,"")).also {
                        require(it.replyTo in 0..maxOf(0,i-6))
                        require(it.packetId.isEmpty() || it.packetId.matches(Regex("[0-9a-f]{64}")))
                    }
                }
            } finally { bytes.fill(0) }
        }
        return Session(h,key.copyOf(),entries).also { s ->
            s.peer=peer
            metadata?.let { meta ->
                val seen=meta.getJSONArray(0)
                require(seen.length()<=8192)
                for(i in 0 until seen.length())s.discarded.add(seen.getString(i))
                s.operation=meta.getString(1)
                s.removedIndex=meta.getInt(2)
                s.hideChat=meta.getBoolean(3)
                val parts=meta.getJSONArray(4)
                s.purge=List(parts.length()){parts.getString(it)}
            }
        }
    }

    // entries[0..5] are the fixed compatibility prefix. Message IDs are 1-based.
    // Publish the new encrypted snapshot before pruning derived files. An interrupted
    // operation is completed on unlock before outbox import, never replayed by index.
    internal fun erase(s:Session,position:Int,hide:Boolean,dialogue:CoverDialogue,
                       box:PublicOutbox?,media:MediaFiles) {
        require(dialogue.contact==contact && position in 0..s.entries.size-6 && (!hide || position==0))
        check(!dialogue.cleaning())
        val all=s.entries.drop(6)
        val removed=if(position==0) all else listOf(all[position-1])
        val keep=if(position==0) emptyList() else all.filterIndexed { i,_->i!=position-1 }.map { e ->
            when {
                e.replyTo==position -> e.copy(replyTo=0)
                e.replyTo>position -> e.copy(replyTo=e.replyTo-1)
                else -> e
            }
        }
        fun parts(rows:List<Entry>)=rows.filter{it.media.isNotBlank()}.flatMap{media.filenames(MediaInfo.parse(it.media))}.toSet()
        val purge=(parts(removed)-parts(keep)).toList()
        val op=UUID.randomUUID().toString()
        dialogue.beginErase(op)
        s.operation=op
        s.removedIndex=position
        s.hideChat=hide
        s.purge=purge
        for(e in removed)if(!e.mine && e.packetId.isNotEmpty())s.discarded.add(e.packetId)
        while(s.discarded.size>8192)s.discarded.remove(s.discarded.first())
        s.entries.subList(6,s.entries.size).clear()
        s.entries.addAll(keep)
        save(s,false)
        finishErase(s,dialogue,box,media)
    }
    internal fun finishErase(s:Session,d:CoverDialogue,box:PublicOutbox?,media:MediaFiles) {
        require(d.contact==contact)
        val op=d.erasing() ?: return
        if(op==s.operation) {
            box?.retain(s.entries.drop(6).map{it.packetId})
            media.purge(s.purge)
            d.prune(s.entries,s.removedIndex,op,s.hideChat)
            s.purge=emptyList()
        }
        d.endErase()
    }

    fun save(s: Session, initial: Boolean) {
        contact.checkHeader(s.header.id)
        val old = header()
        require(if (initial) old == null else old?.id == s.header.id)
        require(s.entries.size in 6..(Temporal.LIMIT+6))
        val rows = JSONArray()
        s.entries.forEach { rows.put(JSONArray().put(it.mine).put(it.text).put(it.time).put(it.replyTo).put(it.packetId).put(it.unverified).put(it.media).put(it.author)) }
        if(s.operation.isNotEmpty() || s.discarded.isNotEmpty()) {
            rows.getJSONArray(0).put(JSONArray().put(JSONArray(s.discarded)).put(s.operation)
                .put(s.removedIndex).put(s.hideChat).put(JSONArray(s.purge)))
        }
        val json = rows.toString().toByteArray()
        val bytes = s.peer?.let { state ->
            require(state.size in 1..2621440)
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
        require(enc.size + aad.size + 12 <= 32_000_000)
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
