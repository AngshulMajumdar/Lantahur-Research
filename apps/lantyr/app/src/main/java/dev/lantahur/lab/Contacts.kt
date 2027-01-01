package dev.lantahur.lab

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import java.io.File
import java.util.UUID

/** Stable local identity, never a name, setup token, server address or list index. */
data class ContactId(val uuid: UUID) {
    companion object {
        // Reserved only for histories made by the single-contact version.
        val legacy = ContactId(UUID(0, 0))
        fun fresh() = ContactId(UUID.randomUUID())
        fun parse(value: String) = ContactId(UUID.fromString(value)).also { require(it.toString()==value) }
    }
    override fun toString() = uuid.toString()
    fun scoped(base: String) = if (this == legacy) base else "$base.$uuid"
    fun headerId() = if (this == legacy) UUID.randomUUID() else uuid
    fun checkHeader(id: UUID) = require(this == legacy || uuid == id)
}

data class Contact(val id: ContactId, val alias: String,val group:Boolean=false)

/** Aliases are public on the chat list. No keys, addresses or message bodies here.
 * One process-wide instance in PilotApp. Write the full index atomically before publishing it. */
class ContactBook(private val context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir,"contacts.v1"))
    private var cached: List<Contact>? = null
    private fun checked(name: String): String {
        val clean = name.trim()
        require(clean.length in 1..48 && clean.none { it.isISOControl() ||
            it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' })
        return clean
    }
    @Synchronized fun all(): List<Contact> {
        cached?.let { return it }
        val data = if (file.baseFile.exists() || File(file.baseFile.path+".bak").exists()) {
            val rows = JSONArray(file.readFully().decodeToString())
            List(rows.length()) { i ->
                val pair = rows.getJSONArray(i)
                Contact(ContactId.parse(pair.getString(0)),checked(pair.getString(1)),pair.optBoolean(2,false))
            }
        } else if (File(context.noBackupFilesDir,"thread.v1").exists()) {
            listOf(Contact(ContactId.legacy,"Original chat"))
        } else emptyList()
        check(data.distinctBy { it.id }.size == data.size)
        cached = data
        return data
    }
    @Synchronized fun add(alias: String,group:Boolean=false): Contact {
        val old = all()
        // Keep previously stored names readable, including pre-NFC names.
        fun canonical(s:String)=java.text.Normalizer.normalize(s,java.text.Normalizer.Form.NFC)
        val clean=checked(canonical(alias))
        require(Charsets.UTF_8.newEncoder().canEncode(clean))
        require(clean.codePoints().anyMatch { cp ->
            !Character.isSpaceChar(cp) && Character.getType(cp) !in setOf(
                Character.FORMAT.toInt(), Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt())
        })
        val entry = Contact(ContactId.fresh(),clean,group)
        require(old.none { canonical(it.alias).equals(clean, ignoreCase=true) || it.id == entry.id })
        val next = old + entry
        val rows = JSONArray()
        next.forEach { rows.put(JSONArray().put(it.id.toString()).put(it.alias).put(it.group)) }
        val bytes = rows.toString().toByteArray()
        val out = file.startWrite()
        try { out.write(bytes); file.finishWrite(out) }
        catch (e: Exception) { file.failWrite(out); throw e }
        check(bytes.contentEquals(file.readFully()))
        cached = next
        return entry
    }
}
