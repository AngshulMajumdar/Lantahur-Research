package dev.lantahur.lab

import java.io.*
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class Received(val body:String, val target:String?, val unverified:Boolean,val part:MediaPart?=null,val author:String="")
const val WARNING = "⚠ Unverified sender"

/** Independent directional keys transported in the Signal pairing proofs.
 * Both frame types have an encrypted discriminator. Only an inner Signal
 * message, verified by the unlocked session, can yield a normal Received. */
object SendMode {
    private val aad="Lantahur/pilot/3".toByteArray()
    private val random=SecureRandom()
    fun newKey()=ByteArray(32).also(random::nextBytes)
    fun proof(tag:Int, fingerprint:ByteArray, outgoing:ByteArray):ByteArray {
        require(tag in 1..2 && fingerprint.size==32 && outgoing.size==32)
        return byteArrayOf(tag.toByte())+fingerprint+outgoing
    }
    fun acceptProof(tag:Int, fingerprint:ByteArray, data:ByteArray):ByteArray {
        require(data.size==65 && tag in 1..2 && data[0].toInt()==tag && fingerprint.size==32)
        require(java.security.MessageDigest.isEqual(fingerprint,data.copyOfRange(1,33)))
        return data.copyOfRange(33,65)
    }
    fun sendToken(token:String):String {
        require(token.matches(Regex("[a-f0-9]{64}")))
        val mac=Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(Charsets.US_ASCII),"HmacSHA256"))
        return mac.doFinal("Lantahur/send/v3".toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun seal(key:ByteArray, data:ByteArray):ByteArray {
        require(key.size==32 && data.size in 2..65507)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key,"AES"))
        check(cipher.iv.size==12)
        cipher.updateAAD(aad)
        return byteArrayOf(7)+cipher.iv+cipher.doFinal(data)
    }
    fun locked(key:ByteArray, text:String):ByteArray {
        val raw=ReplyFrame.encode(text,null)
        raw[0]=5
        return try { seal(key,raw) } finally { raw.fill(0) }
    }
    fun authenticated(key:ByteArray,signal:ByteArray):ByteArray {
        require(signal.size>=2)
        return seal(key,byteArrayOf(6)+signal)
    }
    fun open(key:ByteArray, packet:ByteArray, signal:(ByteArray)->ByteArray):Received {
        require(key.size==32 && packet.size in 31..65536 && packet[0].toInt()==7)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,packet,1,12))
        cipher.updateAAD(aad)
        val raw=cipher.doFinal(packet,13,packet.size-13)
        try {
            return when(raw[0].toInt()) {
                5 -> {
                    raw[0]=3
                    Received(ReplyFrame.decode(raw).first,null,true)
                }
                6 -> {
                    val inner=signal(raw.copyOfRange(1,raw.size))
                    try {
                        if(inner.firstOrNull()?.toInt()==8) {
                            val part=MediaPart.decode(inner)
                            Received(part.info.label,null,false,part)
                        } else {
                            val (body,target)=ReplyFrame.decode(inner)
                            Received(body,target,false)
                        }
                    } finally { inner.fill(0) }
                }
                else -> error("Unknown mode")
            }
        } finally { raw.fill(0) }
    }
}

/** Only messages authored in the public view are available to its composer. */
data class PublicLine(val position:Int,val text:String,val time:Long,val id:String,val pending:ByteArray?)
data class SendState(val origin:String,val token:String,val outbound:ByteArray,
                     val count:Int,val lines:List<PublicLine>,val room:String="") {
    init {
        require(count in 0..Temporal.LIMIT && outbound.size==32 && token.matches(Regex("[a-f0-9]{64}")))
        require(lines.size<=count && lines.zipWithNext().all { it.first.position<it.second.position })
        require(lines.map { it.id }.distinct().size==lines.size)
        for (line in lines) {
            require(line.position in 1..count && line.id.matches(Regex("[a-f0-9]{64}")))
            require(line.text.isNotBlank() && line.text.length<=1000)
            require(line.pending==null || ReplyFrame.id(line.pending)==line.id)
        }
    }
    fun add(text:String,time:Long):SendState {
        require(count<Temporal.LIMIT && lines.count { it.pending!=null }<32)
        return addPacket(text,time,SendMode.locked(outbound,text))
    }
    fun addPacket(text:String,time:Long,packet:ByteArray):SendState {
        require(count<Temporal.LIMIT && lines.count {it.pending!=null}<32)
        return copy(count=count+1,lines=lines+PublicLine(count+1,text,time,ReplyFrame.id(packet),packet))
    }
    // Rebuild positions from packet IDs, including locked sends imported at unlock.
    fun retain(ids:List<String>):SendState {
        val positions=ids.withIndex().associate {it.value to it.index+1}
        return copy(count=ids.size,lines=lines.mapNotNull { line ->
            positions[line.id]?.let { line.copy(position=it) }
        })
    }
    fun acknowledge(id:String):SendState {
        require(lines.first { it.pending!=null }.id==id)
        return copy(lines=lines.map { if(it.id==id) it.copy(pending=null) else it })
    }
    fun missing(ids:List<String>):List<PublicLine> {
        val missing=lines.filter { it.position>ids.size }
        for (line in lines) if (line.position<=ids.size) check(ids[line.position-1]==line.id)
        missing.forEachIndexed { i,line -> check(line.position==ids.size+i+1) }
        return missing
    }
    fun encode():ByteArray {
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeUTF(origin);out.writeUTF(token);out.write(outbound)
            out.writeInt(count);out.writeInt(lines.size)
            for (line in lines) {
                out.writeInt(line.position);out.writeUTF(line.text);out.writeLong(line.time);out.writeUTF(line.id)
                out.writeInt(line.pending?.size ?: 0)
                line.pending?.let(out::write)
            }
            if(room.isNotEmpty()) out.writeUTF(room)
        }
        return bytes.toByteArray()
    }
    companion object {
        fun decode(raw:ByteArray):SendState=DataInputStream(raw.inputStream()).use { input ->
            val origin=input.readUTF()
            val token=input.readUTF()
            val key=ByteArray(32).also(input::readFully)
            val count=input.readInt()
            val n=input.readInt()
            require(n in 0..Temporal.LIMIT)
            val lines=List(n) {
                val position=input.readInt()
                val text=input.readUTF()
                val time=input.readLong()
                val id=input.readUTF()
                val size=input.readInt()
                require(size in 0..65536)
                PublicLine(position,text,time,id,if(size==0) null else ByteArray(size).also(input::readFully))
            }
            val room=if(input.available()>0) input.readUTF() else ""
            check(input.available()==0)
            SendState(origin,token,key,count,lines,room)
        }
    }
}
