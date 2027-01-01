package dev.lantahur.lab

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Independent Keystore record. Never store the main bearer, inbound key, Signal state,
 * authenticated text or thread key here. Only the application singleton mutates it. */
internal class PublicOutbox(context:Context, contact:ContactId = ContactId.legacy) : ChatActivity.Composer {
    private val history=context.getSharedPreferences(contact.scoped("dialogue-v1"),0)
    private fun suspended()=history.getString("new-pair",null)!=null
    fun suspendPair(value:Boolean) {
        if(value==suspended())return
        val edit=history.edit()
        if(value)edit.putString("new-pair","pending") else edit.remove("new-pair")
        check(edit.commit())
        if(!value)pump()
    }
    // Keep the local locked-sender history, never forward old packets to a new peer.
    fun replacePair(origin:String,token:String,key:ByteArray,count:Int) {
        val restricted=SendMode.sendToken(token)
        val old=state
        if(old?.token==restricted) {
            check(old.origin==origin && old.outbound.contentEquals(key))
            return
        }
        val lines=old?.lines.orEmpty().filter {it.position<=count}.map { it.copy(pending=null) }
        save(SendState(origin,restricted,key.copyOf(),count,lines))
        old?.outbound?.fill(0)
        broken=false
    }
    private fun cleaning()=history.getString("deleting",null)!=null
    internal fun retain(ids:List<String>) {
        val old=state
        if(old!=null) save(old.retain(ids))
        else if(broken) {
            // No readable public copy. Private state can rebind the composer.
            for(suffix in listOf(".bak",".new","")) {
                val f=File(file.baseFile.path+suffix)
                check(!f.exists() || f.delete())
            }
            broken=false
        }
    }
    private val file=AtomicFile(File(context.noBackupFilesDir,contact.scoped("outbox.v3")))
    private val alias=contact.scoped("lantahur.outbound.v3")
    private val main=Handler(Looper.getMainLooper())
    companion object { private val io=Executors.newFixedThreadPool(2) }
    private var state:SendState?=null
    private var busy=false
    private var broken=false
    private val retry=Runnable { pump() }
    init {
        try {
            if (file.baseFile.exists() || File(file.baseFile.path+".bak").exists()) {
                val sealed=file.readFully()
                val c=Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,sealed,0,12))
                val raw=c.doFinal(sealed,12,sealed.size-12)
                try { state=SendState.decode(raw) } finally { raw.fill(0) }
            }
        } catch (_:Exception) { broken=true }
    }
    private fun key(create:Boolean):SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias,null) as? SecretKey)?.let { return it }
        check(create)
        val gen=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }
    private fun save(next:SendState) {
        val raw=next.encode()
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        val sealed=try {
            c.init(Cipher.ENCRYPT_MODE,key(state==null))
            check(c.iv.size==12)
            c.iv+c.doFinal(raw)
        } finally { raw.fill(0) }
        val stream=file.startWrite()
        try {
            stream.write(sealed)
            file.finishWrite(stream)
        } catch (e:Exception) { file.failWrite(stream);throw e }
        state=next
    }
    fun bind(origin:String,token:String,key:ByteArray,count:Int) {
        if(broken) return
        try { update(origin,token,key,count) }
        catch (_:Exception) { broken=true }
    }
    private fun update(origin:String,token:String,key:ByteArray,count:Int) {
        val old=state
        val restricted=SendMode.sendToken(token)
        if(old==null) save(SendState(origin,restricted,key.copyOf(),count,emptyList()))
        else {
            check(old.origin==origin && old.token==restricted && old.outbound.contentEquals(key))
            check(old.count<=count)
            if(old.count<count) save(old.copy(count=count))
        }
        pump()
    }
    fun roomBind(origin:String,token:String,key:ByteArray,count:Int,roster:String) {
        if(broken)return
        val old=state
        val next=SendState(origin,SendMode.sendToken(token),key,count,old?.lines.orEmpty(),roster)
        if(old!=null) check(old.token==next.token && old.origin==origin && old.outbound.contentEquals(key))
        if(old==null || old.count!=count || old.room!=roster) save(next)
        pump()
    }
    override val available get()=!suspended() && !cleaning() && state!=null && !broken && state?.room!="left"
    override fun lines()=if(cleaning()) emptyList() else state?.lines.orEmpty()
    override fun missing(ids:List<String>):List<PublicLine> {
        // Never deny an authenticated user the private thread because the separate
        // outbox is damaged. Stop sending until the state can be reconciled.
        return try { state?.missing(ids).orEmpty() }
        catch (_:Exception) { broken=true; emptyList() }
    }
    override fun send(text:String) {
        check(available)
        val s=checkNotNull(state)
        val now=System.currentTimeMillis()
        if(s.room.isEmpty()) save(s.add(text,now))
        else {
            val payload=GroupBox.seal(Roster(s.room),s.outbound,true,ReplyFrame.encode(text,null))
            save(s.addPacket(text,now,payload))
        }
        pump()
    }
    override fun pump() {
        val s=state ?: return
        if (broken || busy || cleaning() || suspended()) return
        val line=s.lines.firstOrNull { it.pending!=null } ?: return
        val req=Request(s.origin,s.token,"send",checkNotNull(line.pending))
        busy=true
        main.removeCallbacks(retry)
        io.execute {
            val receipt=runCatching { req.execute() }.getOrNull()
            main.post {
                busy=false
                if(state?.token!=s.token) { pump();return@post }
                if(state?.lines?.none { it.id==line.id }!=false) { pump();return@post }
                val ok=runCatching {
                    check(receipt!=null && java.security.MessageDigest.isEqual(receipt,
                        java.security.MessageDigest.getInstance("SHA-256").digest(line.pending)))
                    save(checkNotNull(state).acknowledge(line.id))
                }.isSuccess
                if (ok) pump() else main.postDelayed(retry,15000)
            }
        }
    }
}
