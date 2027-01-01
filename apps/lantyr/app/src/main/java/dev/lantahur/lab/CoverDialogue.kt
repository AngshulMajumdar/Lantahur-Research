package dev.lantahur.lab

import android.content.Context
import org.json.JSONArray

class CoverDialogue(context: Context, internal val contact: ContactId = ContactId.legacy) {
    private val settings = context.getSharedPreferences("dialogue-v1", Context.MODE_PRIVATE)
    private val prefs = context.getSharedPreferences(contact.scoped("dialogue-v1"), Context.MODE_PRIVATE)
    private val cloud = CloudPreview(context,contact)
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
        private const val PLAN = "temporal-plan-v1"
        val engineLock = Any()
    }
    // A refused proposal never becomes history. Keep just its retry time,
    // using a language-specific slot or opaque packet id in this contact's prefs.
    private fun pauseKey(slot:String)="hold-$language-$slot"
    private fun held(slot:String)=prefs.getLong(pauseKey(slot),0L)-System.currentTimeMillis() in 1..600000L
    private fun defer(slot:String) {
        val previous=prefs.getLong(pauseKey(slot),0L)
        val delay=if(previous==0L) 30000L else 600000L
        prefs.edit().putLong(pauseKey(slot),System.currentTimeMillis()+delay).apply()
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
                if(k.startsWith("reconcile-") && (position==0 || k=="reconcile-"+turns().getOrNull(position-1)))edit.remove(k)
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
                        kept.add(if(line.isNotBlank() && approved(line,kept))line else "")
                    }
                    while(kept.lastOrNull()=="")kept.removeAt(kept.lastIndex)
                    if(kept.isNotEmpty())edit.putString(slot,JSONArray(kept).toString())
                }
            }
            check(edit.commit())
        }
        sync(entries)
    }
    private fun turn(packet:String):String {
        if(packet.length!=64)return ""
        val bytes=java.security.MessageDigest.getInstance("SHA-256")
            .digest(("Lantyr shared preview v1/"+packet).toByteArray(Charsets.US_ASCII))
        val digits="0123456789abcdef"
        return buildString(64){for(b in bytes) {append(digits[(b.toInt() ushr 4) and 15]);append(digits[b.toInt() and 15])}}
    }
    private fun turns()=prefs.getString("turns-v1","").orEmpty().split(',')
    private fun track(entries:List<ThreadStore.Entry>) {
        val ids=entries.drop(seed.size).joinToString(","){turn(it.packetId)}
        if(ids==prefs.getString("turns-v1",null))return
        val edit=prefs.edit().putString("turns-v1",ids)
        // A previous release may already have an offline line. Reconcile it
        // once without hiding it or regenerating the entire conversation.
        if(prefs.getString("turns-v1",null)==null) {
            val existing=visible()
            val keys=ids.split(',')
            for(i in existing.indices) {
                val id=keys.getOrNull(i).orEmpty()
                if(id.isNotEmpty() && existing[i].isNotBlank()) edit.putString("reconcile-"+id,"1")
            }
        }
        check(edit.commit())
    }
    private fun plans(): List<Temporal.Plan> = runCatching {
        prefs.getString(PLAN,null).orEmpty().lineSequence().filter { it.isNotEmpty() }
            .mapIndexed { i,str -> Temporal.decode(str).also { require(it.id==i+1) } }.toList()
    }.getOrDefault(emptyList())
    private fun approved(text:String,prior:List<String>) =
        Temporal.allowed(text,when {
            text.any {it in '\u0980'..'\u09ff'} -> 1
            text.any {it in '\u0900'..'\u097f'} -> 2
            else -> 0
        },prior) && PreviewGuard.assess(text,prior).allow

    // Preserve packet positions. A veto creates a retryable empty preview slot.
    private fun scrub(lines:MutableList<String>,start:Int=0) {
        for(i in start until lines.size) {
            if(lines[i].isNotEmpty() && !approved(lines[i],lines.subList(0,i))) lines[i]=""
        }
    }
    private val policyKey get()="preview-policy-1-$language"
    private fun save(lines:List<String>) = prefs.edit()
        .putString(key,JSONArray(lines).toString()).putBoolean(policyKey,true)
    private fun visible(): List<String> = runCatching {
        val array=JSONArray(prefs.getString(key,"[]") ?: "[]")
        require(array.length()<=Temporal.LIMIT)
        val lines=MutableList(array.length()) { array.getString(it) }
        // Legacy caches predate this policy. Check once per contact and locale.
        if(lines.isNotEmpty() && !prefs.getBoolean(policyKey,false)) {
            scrub(lines)
            save(lines).commit()
        }
        lines
    }.getOrDefault(emptyList())

    // Recover missing plans from the authenticated thread after an interrupted save.
    fun sync(entries: List<ThreadStore.Entry>) {
        track(entries)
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
            for(i in rows.indices) for(lang in Temporal.styles.indices)
                if(prefs.getLong("hold-$lang-$i",0L)!=0L) prefs.edit().remove("hold-$lang-$i").apply()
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
    private fun withDeferred(generated:List<String>,size:Int):List<String> {
        val waiting=staged(deferred)
        if(waiting.isEmpty() && size<=generated.size) return generated
        val combined=MutableList(size) { i -> generated.getOrNull(i) ?: waiting[i.toString()].orEmpty() }
        scrub(combined,generated.size)
        return combined
    }
    private fun queued(ids:List<String>):Map<String,String> {
        val saved=staged()
        if(saved.isEmpty()) return emptyMap()
        val history=withDeferred(visible(),plans().size).toMutableList()
        val accepted=linkedMapOf<String,String>()
        for(id in ids.distinct()) {
            val t=saved[id]?.takeIf { approved(it,history) }
            if(t!=null) accepted[id]=t
            history+=t.orEmpty()
        }
        return accepted
    }
    fun pendingLines(ids:List<String>):List<String> = if(cleaning()) emptyList() else queued(ids).values.toList()
    data class Waiting(val owner:ContactId,val language:Int,val packet:String,val text:String,val stamp:Long?=null,val revision:String?=null)
    fun stage(w:Waiting,ids:List<String>):Boolean {
        if(cleaning() || (w.revision!=null && w.revision!=revision())) return false
        if(w.stamp!=null && !cloud.current(w.stamp)) return false
        if(w.owner!=contact || w.language!=language || settings.getInt("language",0)!=language ||
           w.packet !in ids || !w.packet.matches(Regex("[a-f0-9]{64}"))) return false
        val saved=queued(ids)
        if(w.packet in saved || saved.size>=256 ||
           w.packet!=ids.firstOrNull { it !in saved && !held(it) }) return false
        val prefix=ids.takeWhile { it!=w.packet }.map { saved[it].orEmpty() }
        if(!approved(w.text,withDeferred(visible(),plans().size)+prefix)) return false
        return prefs.edit().remove(pauseKey(w.packet)).putString(staging,encoded(saved+(w.packet to w.text))).commit()
    }
    // Resolve packet IDs only against the opened thread. Bind accepted previews to
    // their actual positions until all earlier lines have been generated.
    private fun advance(old:MutableList<String>,rows:List<Temporal.Plan>,later:MutableMap<String,String>) {
        while(old.size<rows.size && later.isNotEmpty()) {
            val row=rows[old.size]
            val text=later.remove(old.size.toString())
            if(row.act=='M' || (row.mine && row.act=='U')) old+=""
            else if(text!=null && !row.mine && approved(text,old)) old+=text
            else if(held(old.size.toString())) old+=""
            else break
        }
    }
    private fun adopt(entries:List<ThreadStore.Entry>,rows:List<Temporal.Plan>) {
        val saved=staged().toMutableMap()
        val old=visible().toMutableList()
        val later=staged(deferred).toMutableMap()
        val edit=prefs.edit()
        var moved=false
        for(i in rows.indices) {
            val entry=entries[i+seed.size]
            if(entry.packetId.isEmpty()) continue
            val key=pauseKey(entry.packetId)
            val until=prefs.getLong(key,0L)
            if(until!=0L){
                if(held(entry.packetId) && !entry.mine && needsText(rows[i]))
                    edit.putLong(pauseKey(i.toString()),until)
                edit.remove(key)
                moved=true
            }
            val text=saved.remove(entry.packetId) ?: continue
            moved=true
            if(!entry.mine && rows[i].act!='M' && i>=old.size) later[i.toString()]=text
        }
        if(!moved) return
        edit.apply()
        advance(old,rows,later)
        save(old).putString(staging,encoded(saved))
            .putString(deferred,encoded(later)).commit()
    }
    private data class Inbox(val packet:String,val rows:List<Temporal.Plan>,val prior:List<String>)
    internal fun pendingContext(ids:List<String>)=inbox(ids)?.let {it.rows to it.prior}
    private fun inbox(ids:List<String>):Inbox? {
        if(ids.isEmpty()) return null
        val rows=plans().toMutableList()
        val prior=withDeferred(visible(),rows.size).toMutableList()
        while(prior.size<rows.size) prior.add("")
        if(prior.size!=rows.size) return null
        val saved=queued(ids)
        for(id in ids) {
            if(rows.size>=Temporal.LIMIT) return null
            val n=rows.size+1
            rows+=Temporal.Plan(n,false,'S',0,0,(maxOf(1+((n-1)/20)*20,n-5) until n).toList())
            val line=saved[id]
            if(line==null && !held(id)) return Inbox(id,rows,prior)
            prior+=line.orEmpty()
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
        val generated=withDeferred(visible(),rows.size)
        return prior + (1..maxOf(rows.size,sent.lastOrNull()?.position ?: 0)).mapNotNull { position ->
            val own=public[position]
            val row=rows.getOrNull(position-1)
            val cover=generated.getOrNull(position-1)?.takeIf { it.isNotBlank() }
            when {
                row?.act=='M' -> row.mine to "Attachment unavailable"
                own!=null -> true to own.text
                row==null || cover.isNullOrEmpty() -> null
                else -> row.mine to cover
            }
        }
    }
    fun hasModel()=cloud.enabled()
    fun canRequest()=!cleaning() && cloud.available()
    fun pendingStatus()=if(canRequest() && !readyToGenerate()) "AI preview delayed · will retry" else cloud.pendingStatus()
    // 0.10.0 committed empty strings on rejected generations. Revisit these
    // positions in order without erasing later accepted lines or renumbering.
    private fun needsText(row:Temporal.Plan)=row.act!='M' && !(row.mine && row.act=='U')
    private fun next(rows:List<Temporal.Plan>,old:List<String>):Int {
        val ids=turns()
        // New messages take precedence over reconciling cached history.
        return rows.indices.firstOrNull { i ->
            if(!needsText(rows[i])) i>=old.size
            else old.getOrNull(i).isNullOrBlank() && !held(i.toString())
        } ?: rows.indices.firstOrNull {i->
            needsText(rows[i]) && !held(i.toString()) && prefs.getString("reconcile-"+ids.getOrNull(i),null)!=null
        } ?: rows.size
    }
    fun readyToGenerate():Boolean {
        val rows=plans()
        return next(rows,visible())<rows.size
    }
    fun pending():Boolean {
        if(cleaning())return false
        val rows=plans()
        val old=visible()
        return rows.indices.any { it>=old.size || (needsText(rows[it]) && old[it].isBlank()) }
    }
    fun listPreview(sent:List<PublicLine>)=bubbles(sent).takeIf {it.size>seed.size}?.last()?.second
    internal fun request():Pair<List<Temporal.Plan>,List<String>>? {
        val rows=plans()
        val old=visible()
        val i=next(rows,old)
        if(i>=rows.size) return null
        return rows.take(i+1) to List(i) { old.getOrNull(it).orEmpty() }
    }
    // Only accepted generated output is eligible for a locked list preview.
    fun preview(): String? = visible().lastOrNull { it.isNotBlank() }

    data class Candidate(val index: Int, val plan: String, val text: String,
        val owner: ContactId = ContactId.legacy, val localeIndex: Int = 0, val stamp:Long?=null,val revision:String?=null)

    internal fun payload(rows:List<Temporal.Plan>,prior:List<String>):org.json.JSONObject {
        val speakers=prefs.getString("speaker-slots",null)?.split(",").orEmpty()
        return CloudPreview.payload(language,rows,prior,speakers)
    }
    private fun write(rows:List<Temporal.Plan>,prior:List<String>,slot:String,stamp:Long):String? = synchronized(engineLock) {
        if(settings.getInt("language",0)!=language) return null
        val index=if(slot.length==64)null else slot.toIntOrNull()
        val event=if(index==null)turn(slot) else turns().getOrNull(index).orEmpty()
        val saved=if(index!=null && event.isNotEmpty() && prefs.getString("reconcile-"+event,null)!=null)
            visible().getOrNull(index)?.takeIf {approved(it,prior)} else null
        val response=cloud.generate(payload(rows,prior),stamp,event,saved) ?: return null
        if(!cloud.current(stamp) || settings.getInt("language",0)!=language) return null
        if(!approved(response,prior)) {
            defer(slot)
            return null
        }
        response
    }
    fun incoming(ids:List<String>):Waiting? {
        val generation=revision()
        if(cleaning())return null
        val (packet,rows,prior)=inbox(ids) ?: return null
        val stamp=cloud.epoch()
        val text=write(rows,prior,packet,stamp) ?: return null
        return Waiting(contact,language,packet,text,stamp,generation)
    }
    fun generate(): Candidate? {
        val generation=revision()
        if(cleaning())return null
        val (rows,previous)=request() ?: return null
        val index=previous.size
        val row=rows.last()
        val stamp=cloud.epoch()
        val line=if(!needsText(row)) "" else {
            if(!hasModel()) return null
            write(rows,previous,index.toString(),stamp) ?: return null
        }
        return Candidate(index,row.encode(),line,contact,language,if(line.isEmpty())null else stamp,generation)
    }
    fun commit(result: Candidate): Boolean {
        if(cleaning() || (result.revision!=null && result.revision!=revision())) return false
        if(result.stamp!=null && !cloud.current(result.stamp)) return false
        if (result.owner!=contact || result.localeIndex!=language || settings.getInt("language",0)!=language) return false
        val old=visible()
        val rows=plans()
        val i=result.index
        val row=rows.getOrNull(i) ?: return false
        if(i!=next(rows,old) || row.encode()!=result.plan) return false
        if(needsText(row)) {
            if(!approved(result.text,old.take(i))) return false
        } else if(result.text.isNotEmpty()) return false
        val updated=old.toMutableList()
        while(updated.size<i) updated.add("")
        if(i==updated.size) updated.add(result.text) else updated[i]=result.text
        val later=staged(deferred).toMutableMap()
        later.remove(result.index.toString())
        // Filling a gap can change whether a later cached pair is safe.
        scrub(updated,i+1)
        advance(updated,rows,later)
        return save(updated).remove("reconcile-"+turns().getOrNull(i))
            .remove(pauseKey(i.toString())).putString(deferred,encoded(later)).commit()
    }

}
