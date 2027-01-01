package dev.lantahur.lab

import android.content.Context
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject

internal class CloudPreview(context:Context,private val contact:ContactId?=null) {
    private val app=context.applicationContext as? PilotApp
    private val prefs=context.applicationContext.getSharedPreferences("preview-access-v2",Context.MODE_PRIVATE)
    init {
        synchronized(lock) {
            // 2.1.3 used on=false for both access rejection and explicit opt-out.
            // An explicit opt-out always cleared denied. Preserve that choice.
            if(prefs.getBoolean("denied",false)) {
                prefs.edit().putBoolean("on",true).remove("denied").remove("wait")
                    .putLong("epoch",epoch()+1).apply()
            }
        }
    }
    private fun token():String=synchronized(lock) {
        prefs.getString("device",null) ?: ByteArray(32).also { SecureRandom().nextBytes(it) }.hex().also {
            check(prefs.edit().putString("device",it).commit())
        }
    }
    fun id()=MessageDigest.getInstance("SHA-256").digest(token().toByteArray()).hex().take(20)
    fun enabled()=prefs.getBoolean("on",true)
    fun epoch()=prefs.getLong("epoch",0L)
    fun current(stamp:Long)=enabled() && epoch()==stamp
    fun disable()=synchronized(lock){
        prefs.edit().putLong("epoch",epoch()+1).putBoolean("on",false)
            .remove("wait").remove("denied").apply()
    }
    fun enable()=synchronized(lock) {
        if(!enabled()) prefs.edit().putBoolean("on",true).remove("wait")
            .putLong("epoch",epoch()+1).apply()
    }
    private fun paused()=prefs.getLong("wait",0L)-System.currentTimeMillis() in 1..86400000L
    fun available()=enabled() && !paused()
    fun status()=when {
        !enabled()->"AI previews off"
        paused()->"AI previews delayed · will retry"
        else->"AI previews enabled"
    }
    fun pendingStatus()=if(available()) "Preparing AI previews" else status()
    private data class Reply(val code:Int,val data:JSONObject=JSONObject(),val seconds:Long=60L)
    private fun acceptState(reply:Reply) {
        if(reply.code!=200 && reply.code!=422) {
            // A server error never changes the user's switch or asks for an operator.
            val delay=if(reply.code in 401..403) 15L else reply.seconds
            prefs.edit().putLong("wait",System.currentTimeMillis()+1000L*delay).apply()
        } else prefs.edit().remove("wait").apply()
    }
    // The relay checks membership. Only the random preview ID is submitted to
    // that relay. Chat credentials never go to the model or the preview host.
    private fun link():Boolean {
        val owner=app ?: return false
        val chat=contact ?: return false
        return runCatching { owner.mailbox(chat).linkPreviews(id()) }.getOrDefault(false)
    }
    // null means no usable transport or access. An empty string means the
    // provider returned unusable output for this particular position.
    fun generate(body:JSONObject,stamp:Long,turn:String="",priorLine:String?=null):String? {
        if(!current(stamp) || paused())return null
        // A domain-separated digest of the encrypted wire packet, never a
        // local counter or the message text. Strip this envelope before inference.
        val route=if(turn.isEmpty()) "preview" else "shared"
        val data=if(turn.isEmpty())body.toString() else JSONObject().put("turn",turn)
            .put("context",body).also { if(priorLine!=null)it.put("existing",priorLine) }.toString()
        var reply=call(route,data)
        if(reply.code==403 && reply.data.optString("error")=="device" && current(stamp)) {
            if(link() && current(stamp)) reply=call(route,data)
        }
        // Another participant is already generating this line. Poll only for
        // the saved result. The server reserves the provider call atomically.
        var polls=0
        while(reply.code==202 && polls<5 && current(stamp)) {
            Thread.sleep(350L shl polls.coerceAtMost(2))
            if(!current(stamp))return null
            reply=call(route,data)
            polls++
        }
        if(reply.code==202)return null
        synchronized(lock) {
            if(!current(stamp))return null
            acceptState(reply)
            if(reply.code==422) return ""
            if(reply.code!=200)return null
            if(reply.data.length()!=1)return ""
            return reply.data.opt("text") as? String ?: ""
        }
    }
    private fun call(path:String,body:String):Reply = runCatching {
        val conn=URL("$host/v2/$path").openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects=false
            conn.requestMethod="POST"
            conn.connectTimeout=7000
            conn.readTimeout=20000
            conn.useCaches=false
            conn.doOutput=true
            conn.setRequestProperty("Content-Type","application/json")
            conn.setRequestProperty("Authorization","Bearer "+token())
            val bytes=body.toByteArray()
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code=conn.responseCode
            val retry=(conn.getHeaderField("Retry-After")?.toLongOrNull() ?: 60L).coerceIn(10L,86400L)
            val input=when(code) {
                200 -> conn.inputStream
                403 -> conn.errorStream
                else -> null
            }
            val data=input?.use { stream ->
                val buf=ByteArray(2049)
                var n=0
                while(n<buf.size){
                    val got=stream.read(buf,n,buf.size-n)
                    if(got<0) break
                    n+=got
                }
                require(n<buf.size)
                JSONObject(String(buf,0,n,Charsets.UTF_8))
            } ?: JSONObject()
            Reply(code,data,retry)
        } finally { conn.disconnect() }
    }.getOrElse { Reply(0,seconds=15L) }
    companion object {
        private const val host="https://lantahur-v2-preview.nativesequoia64.chatgpt.site"
        private val lock=Any()
        private fun ByteArray.hex()=joinToString(""){"%02x".format(it.toInt() and 255)}
        // Re-index only selected synthetic lines. Never serialize source messages,
        // aliases, attachment bytes, contact UUIDs, timestamps or packet IDs.
        fun payload(language:Int,rows:List<Temporal.Plan>,prior:List<String>,speakers:List<String>):JSONObject {
            val current=rows.last()
            require(current.id==prior.size+1 && language in 0..4)
            fun role(r:Temporal.Plan)=speakers.getOrNull(r.id-1)?.takeIf { it.matches(Regex("G[0-9]{1,2}")) } ?: r.speaker()
            val kept=current.kept.filter { current.id-it in 1 until PreviewGuard.WINDOW && current.act!='U' && rows[it-1].act!='U' && prior[it-1].isNotBlank() &&
                PreviewGuard.assess(prior[it-1],prior.subList(0,it-1)).allow }
            val history=JSONArray()
            for(i in kept)history.put(JSONArray().put(role(rows[i-1])).put(prior[i-1]))
            return JSONObject().put("language",language).put("theme",((current.id-1)/20)%2)
                .put("act",current.act.toString()).put("speaker",role(current))
                .put("reply",kept.indexOf(current.link)+1).put("history",history)
        }
    }
}
