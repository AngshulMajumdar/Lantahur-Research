package dev.lantahur.lab

import android.content.Context
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import java.io.File
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.SamplerConfig
import org.json.JSONArray

class CoverDialogue(context: Context, internal val contact: ContactId = ContactId.legacy) {
    private val settings = context.getSharedPreferences("dialogue-v1", Context.MODE_PRIVATE)
    private val prefs = context.getSharedPreferences(contact.scoped("dialogue-v1"), Context.MODE_PRIVATE)
    private val model = File(context.noBackupFilesDir, MODEL)
    val language = settings.getInt("language", 0).coerceIn(0, 4)
    private fun line(row: String) = row.split('|')[language]
    val seed = listOf(
        "Did you catch the match?|কাল খেলা দেখলি?|कल मैच देखा था?|Kal match ta dekhli?|Kal match dekha?",
        "Only the last few overs.|শুধু শেষ কয়েকটা ওভার।|बस आखिरी कुछ ओवर।|Shudhu last koyekta over.|Bas last ke kuch overs.",
        "That catch at the boundary!|বাউন্ডারিতে ওই ক্যাচটা!|बाउंड्री पर वो कैच!|Boundary te oi catch ta!|Boundary pe woh catch!",
        "I thought it was a six 😂|আমি তো ভাবলাম ছয় 😂|मुझे लगा छक्का है 😂|Ami toh bhablam six 😂|Mujhe laga six hai 😂",
        "Same. Watched the replay twice.|আমিও। দুবার রিপ্লে দেখেছি।|मुझे भी। दो बार रिप्ले देखा।|Amio. Duto replay dekhlam.|Same. Do baar replay dekha.",
        "Perfect timing.|একদম ঠিক সময়ে লাফ দিল।|एकदम सही टाइमिंग।|Timing ta ekdom perfect.|Timing ekdum perfect."
    ).map(::line)

    companion object {
        const val MODEL = "gemma-e4b.litertlm"
        const val SHA = "5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d"
        const val BYTES = 3486040064L
        private const val PLAN = "temporal-plan-v1"
        val engineLock = Any()
    }
    private val key = "temporal-lines-v1-$language"
    internal fun erasing()=prefs.getString("deleting",null)
    internal fun cleaning()=erasing()!=null
    internal fun revision()=prefs.getString("history-revision","").orEmpty()
    internal fun hidden()=prefs.getString("list-hidden",null)=="yes"
    internal fun reveal(){ if(hidden())prefs.edit().remove("list-hidden").commit() }
    internal fun beginErase(op:String) { check(prefs.edit().putString("deleting",op).commit()) }
    internal fun endErase() { check(prefs.edit().remove("deleting").commit()) }
    internal fun prune(entries:List<ThreadStore.Entry>,position:Int,op:String,hide:Boolean) {
        if(revision()!=op) {
            val edit=prefs.edit().remove(PLAN).remove("speaker-slots").putString("history-revision",op)
            if(hide)edit.putString("list-hidden","yes") else edit.remove("list-hidden")
            // Keep surviving accepted lines in all languages at their new positions.
            // Drop stale staging, refusal delays and derived cues when positions change.
            val cues=mutableMapOf<Int,String>()
            for(k in prefs.all.keys) {
                if(k.startsWith("hold-"))edit.remove(k)
                if(k.startsWith("reaction-")) {
                    edit.remove(k)
                    val i=k.substringAfter('-').toIntOrNull() ?: continue
                    if(position>0 && i!=position) prefs.getString(k,null)?.let { cues[if(i>position)i-1 else i]=it }
                }
            }
            for((i,value) in cues)edit.putString("reaction-$i",value)
            for(lang in Temporal.styles.indices) {
                val slot="temporal-lines-v1-$lang"
                val lines=runCatching { JSONArray(prefs.getString(slot,"[]").orEmpty()) }.getOrElse { JSONArray() }
                val later=staged("deferred-v1-$lang")
                edit.remove(slot).remove("deferred-v1-$lang").remove("staged-v1-$lang").remove("preview-policy-1-$lang")
                if(position>0) {
                    val kept=mutableListOf<String>()
                    for(index in 0..entries.size-6) {
                        if(index==position-1)continue
                        val line=lines.optString(index,"").ifBlank { later[index.toString()].orEmpty() }
                        kept.add(if(line.isNotBlank() && Temporal.allowed(line,lang,kept))line else "")
                    }
                    while(kept.lastOrNull()=="")kept.removeAt(kept.lastIndex)
                    if(kept.isNotEmpty())edit.putString(slot,JSONArray(kept).toString())
                }
            }
            check(edit.commit())
        }
        sync(entries)
    }
    private fun plans(): List<Temporal.Plan> = runCatching {
        prefs.getString(PLAN,null).orEmpty().lineSequence().filter { it.isNotEmpty() }
            .mapIndexed { i,str -> Temporal.decode(str).also { require(it.id==i+1) } }.toList()
    }.getOrDefault(emptyList())
    private fun visible(): List<String> = runCatching {
        val array=JSONArray(prefs.getString(key,"[]") ?: "[]")
        require(array.length()<=Temporal.LIMIT)
        List(array.length()) { array.getString(it) }
    }.getOrDefault(emptyList())

    // Recover missing plans from the authenticated thread after an interrupted save.
    fun sync(entries: List<ThreadStore.Entry>) {
        if(entries.any{it.author.isNotEmpty()}) {
            val speakers=entries.drop(seed.size).joinToString(",") {
                when(val label=it.author.substringBefore(" · ")){
                    "Owner"->"G1"
                    else->label.removePrefix("Member ").toIntOrNull()?.let{n->"G$n"}.orEmpty()
                }
            }
            prefs.edit().putString("speaker-slots",speakers).commit()
        }
        val n=entries.size-seed.size
        require(n in 0..Temporal.LIMIT)
        val rows=plans().toMutableList()
        if (rows.size>n || rows.indices.any { rows[it].mine!=entries[it+seed.size].mine ||
                (rows[it].act=='U')!=entries[it+seed.size].unverified }) {
            rows.clear()
            val edit=prefs.edit()
            Temporal.styles.indices.forEach { edit.remove("temporal-lines-v1-$it").remove("deferred-v1-$it") }
            edit.remove(PLAN).commit()
        }
        if (rows.size==n) { adopt(entries,rows); return }
        while (rows.size<n) {
            val item=entries[rows.size+seed.size]
            rows += if(item.media.isNotEmpty()) Temporal.isolated(rows.size+1,item.mine).copy(act='M')
                else if(item.unverified) Temporal.isolated(rows.size+1,item.mine)
                else Temporal.select(rows,item.mine,item.text,item.replyTo) { id -> entries[seed.size+id-1].text }
        }
        prefs.edit().putString(PLAN,rows.joinToString("\n") { it.encode() }).commit()
        adopt(entries,rows)
    }
    // A staged line is bound to an opaque ciphertext ID, never to a list position.
    // No packet bytes or original text are used while the private history is locked.
    private val staging get()="staged-v1-$language"
    private val deferred get()="deferred-v1-$language"
    private fun staged(slot:String=staging):Map<String,String> = runCatching {
        val a=JSONArray(prefs.getString(slot,"[]") ?: "[]")
        require(a.length()<=if(slot==staging) 256 else Temporal.LIMIT)
        (0 until a.length()).associate { i ->
            val item=a.getJSONArray(i)
            item.getString(0) to item.getString(1)
        }
    }.getOrDefault(emptyMap())
    private fun encoded(map:Map<String,String>):String {
        val a=JSONArray()
        for((id,text) in map) a.put(JSONArray().put(id).put(text))
        return a.toString()
    }
    fun pendingLines(ids:List<String>):List<String> {
        if(cleaning())return emptyList()
        val saved=staged()
        return ids.mapNotNull { saved[it]?.takeIf { t -> Temporal.allowed(t,language,emptyList()) } }
    }
    data class Waiting(val owner:ContactId,val language:Int,val packet:String,val text:String,val revision:String?=null)
    fun stage(w:Waiting,ids:List<String>):Boolean {
        if(cleaning() || (w.revision!=null && w.revision!=revision())) return false
        if(w.owner!=contact || w.language!=language || settings.getInt("language",0)!=language ||
           w.packet !in ids || !w.packet.matches(Regex("[a-f0-9]{64}"))) return false
        val saved=staged().filterKeys {it in ids}
        if(w.packet in saved || saved.size>=256 ||
           !Temporal.allowed(w.text,language,visible()+saved.values)) return false
        return prefs.edit().putString(staging,encoded(saved+(w.packet to w.text))).commit()
    }
    // Resolve packet IDs only against the opened thread. Bind accepted previews to
    // their actual positions until all earlier lines have been generated.
    private fun advance(old:MutableList<String>,rows:List<Temporal.Plan>,later:MutableMap<String,String>) {
        while(old.size<rows.size && later.isNotEmpty()) {
            val row=rows[old.size]
            val text=later.remove(old.size.toString())
            if(row.act=='M' || (row.mine && row.act=='U')) old+=""
            else if(text!=null && !row.mine && Temporal.allowed(text,language,old)) old+=text
            else break
        }
    }
    private fun adopt(entries:List<ThreadStore.Entry>,rows:List<Temporal.Plan>) {
        val saved=staged().toMutableMap()
        if(saved.isEmpty()) return
        val old=visible().toMutableList()
        val later=staged(deferred).toMutableMap()
        for(i in rows.indices) {
            val entry=entries[i+seed.size]
            val text=saved.remove(entry.packetId) ?: continue
            if(!entry.mine && rows[i].act!='M' && i>=old.size) later[i.toString()]=text
        }
        advance(old,rows,later)
        prefs.edit().putString(key,JSONArray(old).toString()).putString(staging,encoded(saved))
            .putString(deferred,encoded(later)).commit()
    }
    internal fun pendingContext(ids:List<String>):Pair<List<Temporal.Plan>,List<String>>? {
        val rows=plans().toMutableList()
        val prior=visible().toMutableList()
        if(rows.size!=prior.size || ids.isEmpty()) return null
        val saved=staged()
        for(id in ids) {
            if(rows.size>=Temporal.LIMIT) return null
            val n=rows.size+1
            rows+=Temporal.Plan(n,false,'S',0,0,(maxOf(1+((n-1)/20)*20,n-5) until n).toList())
            val line=saved[id] ?: return rows to prior
            prior+=line
        }
        return null
    }
    fun lines()=seed+visible().filter { it.isNotEmpty() }
    fun outgoing(index: Int)=plans().getOrNull(index)?.mine ?: true
    fun bubbles(sent:List<PublicLine>): List<Pair<Boolean,String>> {
        val rows=plans()
        val prior=seed.mapIndexed { i,v -> (i%2==1) to v }
        if(cleaning())return prior
        val public=sent.associateBy { it.position }
        val generated=visible()
        // A packet's accepted line is available even while an earlier turn is pending.
        val waiting=staged(deferred)
        return prior + (1..maxOf(rows.size,sent.lastOrNull()?.position ?: 0)).mapNotNull { position ->
            val own=public[position]
            val row=rows.getOrNull(position-1)
            val cover=generated.getOrNull(position-1)?.takeIf { it.isNotBlank() }
                ?: waiting[(position-1).toString()]?.takeIf { Temporal.allowed(it,language,emptyList()) }
            when {
                row?.act=='M' -> row.mine to "Attachment unavailable"
                own!=null -> true to own.text
                row==null || cover.isNullOrEmpty() -> null
                else -> row.mine to cover
            }
        }
    }
    fun hasModel()=model.isFile && model.length()==BYTES
    // 0.10.0 committed empty strings on rejected generations. Revisit these
    // positions in order without erasing later accepted lines or renumbering.
    private fun needsText(row:Temporal.Plan)=row.act!='M' && !(row.mine && row.act=='U')
    private fun next(rows:List<Temporal.Plan>,old:List<String>):Int =
        rows.indices.firstOrNull { it>=old.size || (needsText(rows[it]) && old[it].isBlank()) } ?: rows.size
    fun pending():Boolean {
        if(cleaning())return false
        val rows=plans()
        return next(rows,visible())<rows.size
    }
    fun listPreview(sent:List<PublicLine>)=bubbles(sent).takeIf {it.size>seed.size}?.last()?.second
    internal fun request():Pair<List<Temporal.Plan>,List<String>>? {
        val rows=plans()
        val old=visible()
        val i=next(rows,old)
        if(i>=rows.size) return null
        return rows.take(i+1) to old.take(i)
    }
    // Only accepted generated output is eligible for a locked list preview.
    fun preview(): String? = visible().lastOrNull { it.isNotBlank() }

    data class Candidate(val index: Int, val plan: String, val text: String,
        val owner: ContactId = ContactId.legacy, val localeIndex: Int = 0,val revision:String?=null)

    // Vary sampling without including the nickname, UUID or messages in the prompt.
    internal fun samplingSeed(index: Int, trial: Int): Int =
        510000 + (contact.uuid.hashCode() and 0x3fffffff) + index * 2 + trial

    fun recordCue(turn:Int,category:Char) {
        if(category !in "ABC" || plans().getOrNull(turn-1)?.act!='M') return
        prefs.edit().putString("reaction-$turn",category.toString()).commit()
    }
    fun promptFor(rows:List<Temporal.Plan>,previous:List<String>):String {
        val prompt=Temporal.prompt(language,rows,previous,prefs.getString("speaker-slots",null)?.split(",").orEmpty())
        val slot=rows[previous.size]
        if(slot.act=='U') return prompt
        val photo=slot.kept.lastOrNull {rows[it-1].act=='M'} ?: return prompt
        val hint=when(prefs.getString("reaction-$photo",null)) {
            "A" -> "A friend shared a picture. You may appreciate a colour."
            "B" -> "A friend shared a picture. You may respond to a small everyday detail."
            "C" -> "A friend shared a picture. You may acknowledge it briefly."
            else -> return prompt
        }
        return "$hint Do not describe the original image. $prompt"
    }
    private fun <T> runEngine(vision:Boolean=false,operation: (Engine)->T): T = synchronized(engineLock) {
        require(hasModel())
        Engine(EngineConfig(modelPath=model.absolutePath,backend=Backend.CPU(threadCount=4),
            visionBackend=if(vision) Backend.CPU(threadCount=2) else null,
            maxNumTokens=2048,cacheDir=model.parentFile!!.absolutePath)).use { engine ->
            engine.initialize()
            operation(engine)
        }
    }
    private fun write(engine: Engine,rows: List<Temporal.Plan>,previous: List<String>,attempt:Int=0): String {
        val prompt=promptFor(rows,previous)
        for (trial in 0..1) {
            val config=ConversationConfig(samplerConfig=SamplerConfig(topK=20,topP=0.9,
                temperature=0.5,seed=samplingSeed(previous.size,trial+attempt*2)),maxOutputToken=64)
            val result=engine.createConversation(config).use { it.sendMessage(prompt).toString().trim() }
            if (Temporal.allowed(result,language,previous)) return result
        }
        // Leave this position pending after two failed checks. Never fall back to private text.
        return ""
    }
    // Only a validated response style may leave this call. Never use a caption as cover text.
    fun inspectImage(data:ByteArray,allowed:()->Boolean):Char? {
        val bounds=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
        android.graphics.BitmapFactory.decodeByteArray(data,0,data.size,bounds)
        if(bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192 ||
           bounds.outWidth.toLong()*bounds.outHeight>24000000L || !allowed()) return null
        return synchronized(engineLock) {
            if(!allowed()) return@synchronized null
            runEngine(vision=true) { engine ->
                if(!allowed()) return@runEngine null
                val question="Pick a conversational response for this picture. A for appreciating scenery or colours, B for food or everyday objects, C for any other image. Return only A, B or C."
                val inputs=Contents.of(Content.ImageBytes(data),Content.Text(question))
                engine.createConversation(ConversationConfig(maxOutputToken=8)).use { chat ->
                    chat.sendMessage(inputs).toString().trim().singleOrNull()?.takeIf { it in "ABC" }
                }
            }
        }
    }
    fun incoming(ids:List<String>):Waiting? {
        val generation=revision()
        if(cleaning())return null
        val (rows,prior)=pendingContext(ids) ?: return null
        val packet=ids.first { it !in staged() }
        val text=runEngine {write(it,rows,prior)}
        return if(text.isBlank()) null else Waiting(contact,language,packet,text,generation)
    }
    fun generate(attempt:Int=0): Candidate? {
        val generation=revision()
        if(cleaning())return null
        val (rows,previous)=request() ?: return null
        val index=previous.size
        val row=rows.last()
        val line=if(!needsText(row)) "" else {
            if(!hasModel()) return null
            runEngine { write(it,rows,previous,attempt) }.takeIf { it.isNotBlank() } ?: return null
        }
        return Candidate(index,row.encode(),line,contact,language,generation)
    }
    fun commit(result: Candidate): Boolean {
        if(cleaning() || (result.revision!=null && result.revision!=revision())) return false
        if (result.owner!=contact || result.localeIndex!=language || settings.getInt("language",0)!=language) return false
        val old=visible()
        val rows=plans()
        val i=result.index
        val row=rows.getOrNull(i) ?: return false
        if(i!=next(rows,old) || row.encode()!=result.plan) return false
        if(needsText(row)) {
            if(!Temporal.allowed(result.text,language,old.take(i))) return false
        } else if(result.text.isNotEmpty()) return false
        val updated=old.toMutableList()
        if(i==updated.size) updated.add(result.text) else updated[i]=result.text
        val later=staged(deferred).toMutableMap()
        later.remove(result.index.toString())
        advance(updated,rows,later)
        return prefs.edit().putString(key,JSONArray(updated).toString()).putString(deferred,encoded(later)).commit()
    }

    /** Synthetic one-phone check. Does not read or mutate the chat queue or use a relay. */
    fun resetProbe(): String = runEngine { engine ->
        val plan=mutableListOf<Temporal.Plan>()
        val prior=mutableListOf<String>()
        for (turn in 1..22) {
            val quote=if (turn==22) 20 else 0
            val row=Temporal.select(plan,turn%2==0,"Sample $turn?",quote) { "Sample $it?" }
            plan.add(row)
            if (turn==21) check(row.kept.isEmpty())
            if (turn==22) check(row.kept==listOf(20,21) && row.link==20)
            prior += if (turn<20) seed[(turn-1)%seed.size] else write(engine,plan,prior)
        }
        check(prior.takeLast(3).all { it.isNotEmpty() })
        prior.takeLast(3).mapIndexed { i,line -> "${i+20}   $line" }.joinToString("\n\n")
    }
}
