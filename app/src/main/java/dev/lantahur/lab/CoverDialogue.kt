package dev.lantahur.lab

import android.content.Context
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import java.io.File
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.SamplerConfig
import org.json.JSONArray

class CoverDialogue(context: Context) {
    private val prefs = context.getSharedPreferences("dialogue-v1", Context.MODE_PRIVATE)
    private val model = File(context.noBackupFilesDir, MODEL)
    val language = prefs.getInt("language", 0).coerceIn(0, 4)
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
        val n=entries.size-seed.size
        require(n in 0..Temporal.LIMIT)
        val rows=plans().toMutableList()
        if (rows.size>n || rows.indices.any { rows[it].mine!=entries[it+seed.size].mine ||
                (rows[it].act=='U')!=entries[it+seed.size].unverified }) {
            rows.clear()
            val edit=prefs.edit()
            Temporal.styles.indices.forEach { edit.remove("temporal-lines-v1-$it") }
            edit.remove(PLAN).commit()
        }
        if (rows.size==n) return
        while (rows.size<n) {
            val item=entries[rows.size+seed.size]
            rows += if(item.unverified) Temporal.isolated(rows.size+1,item.mine)
                else Temporal.select(rows,item.mine,item.text,item.replyTo) { id -> entries[seed.size+id-1].text }
        }
        prefs.edit().putString(PLAN,rows.joinToString("\n") { it.encode() }).commit()
    }
    fun lines()=seed+visible().filter { it.isNotEmpty() }
    fun outgoing(index: Int)=plans().getOrNull(index)?.mine ?: true
    fun bubbles(sent:List<PublicLine>): List<Pair<Boolean,String>> {
        val rows=plans()
        val prior=seed.mapIndexed { i,v -> (i%2==1) to v }
        val public=sent.associateBy { it.position }
        val generated=visible()
        return prior + (1..maxOf(rows.size,sent.lastOrNull()?.position ?: 0)).mapNotNull { position ->
            val own=public[position]
            val row=rows.getOrNull(position-1)
            val cover=generated.getOrNull(position-1)
            when {
                own!=null -> true to own.text
                row==null || cover.isNullOrEmpty() -> null
                else -> row.mine to cover
            }
        }
    }
    fun hasModel()=model.isFile && model.length()==BYTES
    fun pending()=visible().size<plans().size
    data class Candidate(val index: Int, val plan: String, val text: String)

    private fun <T> runEngine(operation: (Engine)->T): T = synchronized(engineLock) {
        require(hasModel())
        Engine(EngineConfig(modelPath=model.absolutePath,backend=Backend.CPU(threadCount=4),
            maxNumTokens=2048,cacheDir=model.parentFile!!.absolutePath)).use { engine ->
            engine.initialize()
            operation(engine)
        }
    }
    private fun write(engine: Engine,rows: List<Temporal.Plan>,previous: List<String>): String {
        val prompt=Temporal.prompt(language,rows,previous)
        for (trial in 0..1) {
            val config=ConversationConfig(samplerConfig=SamplerConfig(topK=20,topP=0.9,
                temperature=0.5,seed=510000+previous.size*2+trial),maxOutputToken=64)
            val result=engine.createConversation(config).use { it.sendMessage(prompt).toString().trim() }
            if (Temporal.allowed(result,language,previous)) return result
        }
        // Hidden slot preserves indexing after two failed checks. Never fall back to private text.
        return ""
    }
    fun generate(): Candidate? {
        val rows=plans()
        val previous=visible()
        val index=previous.size
        if (!hasModel() || index !in rows.indices) return null
        val line=if(rows[index].mine && rows[index].act=='U') "" else runEngine { write(it,rows,previous) }
        return Candidate(index,rows[index].encode(),line)
    }
    fun commit(result: Candidate): Boolean {
        val old=visible()
        if (prefs.getInt("language",0)!=language || result.index!=old.size ||
            plans().getOrNull(result.index)?.encode()!=result.plan) return false
        if (result.text.isNotEmpty() && !Temporal.allowed(result.text,language,old)) return false
        return prefs.edit().putString(key,JSONArray(old+result.text).toString()).commit()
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
