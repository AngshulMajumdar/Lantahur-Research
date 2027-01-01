package dev.lantahur.lab

import java.security.MessageDigest

/** The reference identifies an encrypted packet. The reference itself travels inside libsignal. */
object ReplyFrame {
    fun id(packet: ByteArray)=MessageDigest.getInstance("SHA-256").digest(packet)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    fun encode(text: String,target: String?): ByteArray {
        require(text.isNotBlank() && text.length<=1000)
        val bytes=text.encodeToByteArray(throwOnInvalidSequence=true)
        if (target==null) return byteArrayOf(3)+bytes
        require(target.matches(Regex("[0-9a-f]{64}")))
        return byteArrayOf(4)+target.toByteArray(Charsets.US_ASCII)+bytes
    }
    fun decode(bytes: ByteArray): Pair<String,String?> {
        require(bytes.isNotEmpty())
        val target=when (bytes[0].toInt()) {
            3 -> null
            4 -> {
                require(bytes.size>=66)
                bytes.decodeToString(1,65,throwOnInvalidSequence=true).also {
                    require(it.matches(Regex("[0-9a-f]{64}")))
                }
            }
            else -> error("Unknown message type")
        }
        val offset=if (target==null) 1 else 65
        require(bytes.size-offset in 1..4000)
        val body=bytes.decodeToString(offset,bytes.size,throwOnInvalidSequence=true)
        require(body.isNotBlank() && body.length<=1000)
        return body to target
    }
}

/** Authenticated inside Signal. Every part is self-describing so a restart does
 * not need a plaintext transfer index. One visible chat row per complete file. */
data class MediaInfo(val uuid:java.util.UUID,val name:String,val mime:String,val size:Int,val digest:String) {
    init {
        require(name.length in 1..120 && name.isNotBlank() && name.none {
            it.isISOControl() || it=='/' || it=='\\' || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
        require(name!="." && name!=".." && mime in formats && size in 1..MAX)
        require(digest.matches(Regex("[a-f0-9]{64}")))
    }
    val count get()=(size+CHUNK-1)/CHUNK
    val label get()=when { mime.startsWith("image/")->"Photo";mime.startsWith("video/")->"Video";else->"Document" }
    fun write(out:java.io.DataOutputStream) {
        out.writeLong(uuid.mostSignificantBits);out.writeLong(uuid.leastSignificantBits)
        out.writeUTF(name);out.writeUTF(mime);out.writeInt(size);out.writeUTF(digest)
    }
    fun header():String {
        val b=java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(b).use { write(it) }
        return java.util.Base64.getEncoder().encodeToString(b.toByteArray())
    }
    fun parts(bytes:ByteArray):List<MediaPart> {
        check(bytes.size==size && ReplyFrame.id(bytes)==digest)
        return List(count) {i-> MediaPart(this,i,bytes.copyOfRange(i*CHUNK,minOf(size,(i+1)*CHUNK)))}
    }
    companion object {
        const val CHUNK=52*1024
        const val MAX=1536*1024
        val formats=setOf("image/jpeg","image/webp","image/png","image/gif","image/heic","video/mp4","video/webm",
            "application/pdf","text/plain","text/csv","application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation")
        fun read(input:java.io.DataInputStream)=MediaInfo(java.util.UUID(input.readLong(),input.readLong()),
            input.readUTF(),input.readUTF(),input.readInt(),input.readUTF())
        fun parse(s:String)=java.io.DataInputStream(java.util.Base64.getDecoder().decode(s).inputStream()).use {
            read(it).also { _ -> require(it.available()==0) }
        }
    }
}
data class MediaPart(val info:MediaInfo,val index:Int,val bytes:ByteArray) {
    init {
        require(index in 0 until info.count && bytes.size==minOf(MediaInfo.CHUNK,info.size-index*MediaInfo.CHUNK))
    }
    fun encode():ByteArray {
        val b=java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(b).use {
            it.writeByte(8);info.write(it);it.writeInt(index);it.writeInt(bytes.size);it.write(bytes)
        }
        return b.toByteArray().let { if(it.size<8192) it.copyOf(8192) else it }
    }
    companion object {
        fun decode(data:ByteArray):MediaPart=java.io.DataInputStream(data.inputStream()).use {
            require(it.readUnsignedByte()==8)
            val meta=MediaInfo.read(it)
            val index=it.readInt()
            val n=it.readInt()
            require(n in 1..minOf(MediaInfo.CHUNK,it.available()))
            val body=ByteArray(n).also(it::readFully)
            require(it.available()==0 || data.size==8192)
            while(it.available()>0) require(it.readUnsignedByte()==0)
            MediaPart(meta,index,body)
        }
    }
}
