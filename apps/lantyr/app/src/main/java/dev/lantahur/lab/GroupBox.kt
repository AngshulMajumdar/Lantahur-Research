package dev.lantahur.lab

import com.google.crypto.tink.*
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import java.io.*
import java.util.Base64
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun String.hexBytes():ByteArray {
    require(matches(Regex("[a-f0-9]{64}")))
    return chunked(2).map{it.toInt(16).toByte()}.toByteArray()
}
internal data class RoomMember(val id:String,val card:ByteArray,val active:Boolean)
internal class Roster(val raw:String) {
    private val obj=JSONObject(raw)
    val me=obj.getString("me")
    val room=obj.getString("room")
    val people=obj.getJSONArray("people").let { rows->
        require(rows.length() in 1..64)
        List(rows.length()){i->
            val item=rows.getJSONObject(i)
            val card=Base64.getDecoder().decode(item.getString("card"))
            val id=item.getString("ident")
            require(card.size in 128..512 && ReplyFrame.id(card)==id)
            RoomMember(id,card,item.getInt("active")==1)
        }
    }
    val active=people.filter{it.active}
    val others=active.filter{it.id!=me}
    val owner get()=room==me
    init {require(active.size in 1..12 && active.any{it.id==me} && active.any{it.id==room} && people.map{it.id}.distinct().size==people.size)}
    fun label(id:String)=if(id==room) "Owner" else "Member "+(people.indexOfFirst{it.id==id}+1)
}

/** One fresh HPKE key set and two separate signing identities per room.
 * The public composer gets only a restricted signing seed and public cards. */
internal object GroupBox {
    init { HybridConfig.register() }
    private val access=InsecureSecretKeyAccess.get()
    fun fresh():ByteArray {
        val handle=KeysetHandle.generateNew(KeyTemplates.get("DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM"))
        return SendMode.newKey()+SendMode.newKey()+TinkProtoKeysetFormat.serializeKeyset(handle,access)
    }
    private fun handle(k:ByteArray)=TinkProtoKeysetFormat.parseKeyset(k.copyOfRange(64,k.size),access)
    fun card(k:ByteArray):ByteArray {
        fun pub(i:Int)=Ed25519Sign.KeyPair.newKeyPairFromSeed(k.copyOfRange(i,i+32)).publicKey
        return pub(0)+pub(32)+TinkProtoKeysetFormat.serializeKeysetWithoutSecret(handle(k).publicKeysetHandle)
    }
    fun seal(r:Roster,seed:ByteArray,locked:Boolean,raw:ByteArray):ByteArray {
        require(r.others.isNotEmpty() && seed.size==32)
        val key=SendMode.newKey()
        try {
            val buffer=ByteArrayOutputStream()
            val out=DataOutputStream(buffer)
            out.writeByte(7);out.writeBoolean(locked);out.write(r.me.hexBytes());out.writeByte(r.others.size)
            r.others.forEach { out.write(it.id.hexBytes()) }
            val context=r.room.hexBytes()+buffer.toByteArray()
            for(p in r.others) {
                val pub=TinkProtoKeysetFormat.parseKeysetWithoutSecret(p.card.copyOfRange(64,p.card.size))
                val wrapped=pub.getPrimitive(HybridEncrypt::class.java).encrypt(key,context)
                out.writeShort(wrapped.size);out.write(wrapped)
            }
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,SecretKeySpec(key,"AES"))
            check(cipher.iv.size==12)
            cipher.updateAAD(context)
            out.write(cipher.iv);out.write(cipher.doFinal(raw))
            val bytes=buffer.toByteArray()
            return (bytes+Ed25519Sign(seed).sign(bytes)).also{require(it.size<=65536)}
        } finally {key.fill(0)}
    }
    fun open(r:Roster,k:ByteArray,packet:ByteArray):Received {
        require(packet.size in 160..65536 && packet[0].toInt()==7 && packet[1].toInt() in 0..1)
        val guest=packet[1].toInt()==1
        val author=r.people.single{it.id.hexBytes().contentEquals(packet.copyOfRange(2,34))}
        val offset=if(guest)32 else 0
        val payload=packet.copyOfRange(0,packet.size-64)
        Ed25519Verify(author.card.copyOfRange(offset,offset+32)).verify(packet.takeLast(64).toByteArray(),payload)
        val n=packet[34].toInt()
        require(n in 1..11 && author.id!=r.me)
        val context=r.room.hexBytes()+payload.copyOfRange(0,35+32*n)
        val input=DataInputStream(payload.inputStream())
        input.skipBytes(35)
        val ids=List(n){ByteArray(32).also(input::readFully)}
        val index=ids.indices.single{ids[it].contentEquals(r.me.hexBytes())}
        val wraps=List(n){ByteArray(input.readUnsignedShort().also{require(it in 1..512)}).also(input::readFully)}
        val key=handle(k).getPrimitive(HybridDecrypt::class.java).decrypt(wraps[index],context)
        val raw=try {
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,ByteArray(12).also(input::readFully)))
            cipher.updateAAD(context)
            cipher.doFinal(input.readBytes())
        }finally{key.fill(0)}
        try {
            val inputBody=DataInputStream(raw.inputStream())
            val name=if(guest) "" else inputBody.readUTF()
            require(name.length<=32 && name.none{it.isISOControl() || it.category==CharCategory.FORMAT})
            val who=r.label(author.id)+(if(name.isEmpty()) "" else " · $name")
            val bodyBytes=inputBody.readBytes()
            if(bodyBytes.first().toInt()==8) {
                require(!guest)
                val part=MediaPart.decode(bodyBytes)
                return Received(part.info.label,null,false,part,who)
            }
            val (body,ref)=ReplyFrame.decode(bodyBytes)
            require(!guest || ref==null)
            return Received(body,ref,guest,null,who)
        } finally {raw.fill(0)}
    }
}
