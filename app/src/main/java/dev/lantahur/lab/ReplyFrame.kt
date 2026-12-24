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
