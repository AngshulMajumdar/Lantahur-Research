package dev.lantahur.lab

import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal object Pairing {
    const val ORIGIN = "https://lantahur-mailbox.nativesequoia64.chatgpt.site"
    private val token = Regex("[a-f0-9]{64}")
    private val digits = Regex("[0-9]{8}")
    data class Result(val setup:String, val display:String)
    class Failure(val reason:String):Exception(reason)
    const val SHARE_PREFIX="Lantyr pairing code:"
    const val GROUP_PREFIX="Lantyr group code:"
    // Keep existing invitations usable across the change in display name.
    private val prefixes=listOf(SHARE_PREFIX,GROUP_PREFIX,"Lantahur pairing code:","Lantahur group code:")
    fun normalize(raw:String):String {
        require(raw.length<=128)
        val trimmed=raw.trim()
        val code=trimmed.removePrefix(prefixes.firstOrNull { trimmed.startsWith(it) }.orEmpty()).filterNot { it.isWhitespace() || it=='-' }
        require(code.length==8 && code.all { it.isDigit() })
        return code.map { Character.digit(it,10) }.joinToString("").also { require(digits.matches(it)) }
    }
    fun format(code:String)=normalize(code).chunked(4).joinToString(" ")
    fun connect(input:String?):Result {
        val creating=input==null
        val data=input?.let(::normalize).orEmpty().toByteArray(Charsets.US_ASCII)
        val op=if(creating) "start" else "join"
        val c=URL("$ORIGIN/code/$op").openConnection() as HttpsURLConnection
        try {
            c.connectTimeout=8000
            c.readTimeout=12000
            c.instanceFollowRedirects=false
            c.useCaches=false
            c.requestMethod="POST"
            c.setRequestProperty("Content-Type","application/octet-stream")
            c.setRequestProperty("X-Lantahur","1")
            c.doOutput=true
            c.setFixedLengthStreamingMode(data.size)
            c.outputStream.use {it.write(data)}
            when(c.responseCode) {
                410 -> throw Failure("Incorrect, expired or already used. Check the code or get a new one.")
                429 -> throw Failure("Too many attempts. Wait a minute and try again.")
                200 -> Unit
                else -> throw Failure("Pairing service unavailable. Please try again.")
            }
            val raw=c.inputStream.use { stream ->
                val bytes=ByteArray(if(creating) 73 else 64)
                java.io.DataInputStream(stream).readFully(bytes)
                check(stream.read()==-1)
                String(bytes,Charsets.US_ASCII)
            }
            val access=raw.substringBefore('.')
            check(token.matches(access))
            val code=if(creating) raw.substringAfter('.').also {check(digits.matches(it))} else ""
            return Result(ORIGIN+"#"+(if(creating) "A" else "B")+"#"+access,code)
        } finally { c.disconnect() }
    }
}
