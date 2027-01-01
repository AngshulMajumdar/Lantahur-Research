package dev.lantahur.lab

import android.content.Context
import android.util.AtomicFile
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.*
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

/**
 * A mailbox for sealed packets only. No ratchet, vault key, unwrapped message
 * or cover-generation input belongs in this file. One owner per contact.
 * A successful disk commit must precede any remote acknowledgement.
 */
class RelaySpool(context:Context, val id:ContactId) {
    private val file=AtomicFile(File(context.noBackupFilesDir,id.scoped("delivery.v1")))
    private val alias=id.scoped("lantahur.delivery.v1")
    private data class State(val origin:String,val token:String,val incoming:List<ByteArray>,
                             val outgoing:List<ByteArray>,val last:String)
    private var current:State?=null
    private var owner:Any?=null
    private var pulling=false
    private var loaded=false
    private fun key(create:Boolean):SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
        (store.getKey(alias,null) as? SecretKey)?.let{return it}
        check(create)
        val gen=KeyGenerator.getInstance("AES","AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return gen.generateKey()
    }
    private fun read():State? {
        if(loaded) return current
        if(file.baseFile.exists() || File(file.baseFile.path+".bak").exists()) {
            val bytes=file.readFully()
            require(bytes.size in 29..MAX)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,bytes,0,12))
            cipher.updateAAD(alias.toByteArray())
            val plain=cipher.doFinal(bytes,12,bytes.size-12)
            try {
                current=DataInputStream(plain.inputStream()).use { input ->
                    fun packets(limit:Int):List<ByteArray> {
                        val count=input.readInt()
                        require(count in 0..limit)
                        return List(count) {
                            val size=input.readInt()
                            require(size in 2..65536 && size<=input.available())
                            ByteArray(size).also(input::readFully)
                        }
                    }
                    State(input.readUTF(),input.readUTF(),packets(CAP),packets(32),input.readUTF()).also {
                        check(input.available()==0)
                    }
                }
            } finally {plain.fill(0)}
        }
        loaded=true
        return current
    }
    private fun save(s:State) {
        val buf=ByteArrayOutputStream()
        DataOutputStream(buf).use { out ->
            out.writeUTF(s.origin);out.writeUTF(s.token)
            for(batch in listOf(s.incoming,s.outgoing)) {
                out.writeInt(batch.size)
                for(p in batch) {out.writeInt(p.size);out.write(p)}
            }
            out.writeUTF(s.last)
        }
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE,key(current==null))
        check(c.iv.size==12)
        c.updateAAD(alias.toByteArray())
        val raw=buf.toByteArray()
        val sealed=try {c.iv+c.doFinal(raw)} finally {raw.fill(0)}
        require(sealed.size<=MAX)
        val out=file.startWrite()
        try {out.write(sealed);out.fd.sync();file.finishWrite(out)}
        catch(e:Exception){file.failWrite(out);throw e}
        check(file.readFully().contentEquals(sealed))
        current=s
        loaded=true
    }
    private val history=context.getSharedPreferences(id.scoped("dialogue-v1"),0)
    private fun suspended()=history.getString("new-pair",null)!=null
    @Synchronized fun replacePair(client:Any,origin:String,token:String) {
        check(owner==null || owner===client)
        val old=read()
        if(old?.token!=token) {
            save(State(origin,token,emptyList(),emptyList(),""))
            val editor=history.edit()
            for(i in Temporal.styles.indices)editor.remove("staged-v1-$i")
            editor.putString("history-revision",java.util.UUID.randomUUID().toString())
            check(editor.commit())
        }
    }
    @Synchronized fun attach(client:Any,origin:String,token:String,queue:List<ByteArray>,last:ByteArray) {
        check(owner==null || owner===client)
        val s=read() ?: State(origin,token,emptyList(),emptyList(),"")
        check(origin==s.origin && token==s.token)
        val sent=queue.filter { it.firstOrNull()?.toInt()==7 }
        val known=if(last.size==32) last.joinToString(""){"%02x".format(it)} else s.last
        if(current==null || known!=s.last || sent.size!=s.outgoing.size ||
           sent.indices.any { !sent[it].contentEquals(s.outgoing[it]) })
            save(s.copy(outgoing=sent.map { it.copyOf() },last=known))
        owner=client
    }
    internal fun linkPreviews(device:String):Boolean {
        require(Regex("[a-f0-9]{20}").matches(device))
        val access=synchronized(this) {
            val s=read() ?: return false
            if(s.origin!=Pairing.ORIGIN && s.origin!=Pairing.ORIGIN+"/g") return false
            s.token
        }
        // Always use the built-in relay and release the mailbox lock before I/O.
        val bytes=Request(Pairing.ORIGIN,access,"preview/link",device.toByteArray(Charsets.US_ASCII)).execute()
        return bytes.contentEquals(byteArrayOf(1))
    }
    @Synchronized fun detach(client:Any) {if(owner===client) owner=null}
    @Synchronized fun paused(client:Any)=owner===client && pulling
    @Synchronized fun first(client:Any):ByteArray? {
        check(owner===client && !pulling)
        return read()?.incoming?.firstOrNull()
    }
    @Synchronized fun consumed(client:Any,packet:ByteArray) {
        check(owner===client && !pulling)
        val s=checkNotNull(read())
        check(s.incoming.first().contentEquals(packet))
        save(s.copy(incoming=s.incoming.drop(1),last=ReplyFrame.id(packet)))
    }
    @Synchronized fun previewIds():List<String> = read()?.incoming?.filter { it.size<8192 }?.map(ReplyFrame::id).orEmpty()
    @Synchronized fun waiting():List<String> = read()?.incoming?.map(ReplyFrame::id).orEmpty()
    @Synchronized fun unattended()=owner==null && !suspended()
    @Synchronized private fun reserve():State? {
        if(owner!=null || pulling || suspended()) return null
        return read()?.also {pulling=true}
    }
    internal fun collect(limit:Int=8,allowed:()->Boolean={true},execute:(Request)->ByteArray={it.execute()}):Int {
        val start=reserve() ?: return 0
        var added=0
        try {
            for(packet in start.outgoing) {
                if(!allowed() || !unattended() || synchronized(this){current?.token!=start.token}) return added
                val receipt=try {
                    execute(Request(start.origin,SendMode.sendToken(start.token),"send",packet))
                } catch (e:RoomError) {
                    if(e.code==429 || e.code==409) break else throw e
                } catch (_:RelayLimit) {
                    // Keep the outgoing head for a later collection. Inbound capacity is independent.
                    break
                }
                check(MessageDigest.isEqual(receipt,MessageDigest.getInstance("SHA-256").digest(packet)))
                synchronized(this) {
                    val s=checkNotNull(current)
                    if(s.token==start.token && s.outgoing.firstOrNull()?.contentEquals(packet)==true) save(s.copy(outgoing=s.outgoing.drop(1)))
                }
            }
            repeat(limit) {
                if(!allowed() || !unattended() || synchronized(this){current?.token!=start.token || current!!.incoming.size>=CAP}) return added
                val data=execute(Request(start.origin,start.token,"next",ByteArray(0)))
                if(data.isEmpty()) return added
                require(data.size in 31..65536 && data[0].toInt()==7)
                val digest=MessageDigest.getInstance("SHA-256").digest(data)
                synchronized(this) {
                    val s=checkNotNull(current)
                    if(s.token!=start.token || suspended())return added
                    if(ReplyFrame.id(data)!=s.last && s.incoming.none { it.contentEquals(data) }) {
                        save(s.copy(incoming=s.incoming+listOf(data.copyOf())))
                        added++
                    }
                }
                execute(Request(start.origin,start.token,"ack",digest))
            }
        } finally { synchronized(this){pulling=false} }
        return added
    }
    companion object {
        private const val CAP=256
        private const val MAX=20*1024*1024
    }
}
