package dev.lantahur.lab

import java.io.*
import java.util.UUID

/** Each piece remains in app-private storage under a separate authenticated reference. */
internal class MediaFiles(root:File,private val id:ContactId) {
    private val dir=File(root,id.scoped("attachments")).apply {check(isDirectory || mkdirs())}
    private fun ref(info:MediaInfo,i:Int):AttachmentStore.Ref {
        val h=java.security.MessageDigest.getInstance("SHA-256").digest((info.header()+"." + i).toByteArray())
        val r=java.nio.ByteBuffer.wrap(h)
        return AttachmentStore.Ref(id.uuid,info.uuid,UUID(r.long,r.long))
    }
    fun save(part:MediaPart,key:ByteArray) {
        val r=ref(part.info,part.index)
        val f=File(dir,r.id.toString())
        if(f.exists()) {
            val sink=ByteArrayOutputStream()
            AttachmentStore.read(f,key,r,sink)
            check(sink.toByteArray().contentEquals(part.bytes))
        } else {
            val meta=AttachmentStore.Metadata(part.info.name,part.info.mime,part.bytes.size.toLong())
            AttachmentStore.seal(dir,key,r,meta,part.bytes.inputStream())
        }
    }
    fun filenames(info:MediaInfo)=List(info.count){ ref(info,it).id.toString() }
    fun purge(names:List<String>) {
        for(name in names) {
            require(UUID.fromString(name).toString()==name)
            val file=File(dir,name)
            check(!file.exists() || file.delete())
        }
    }
    fun load(info:MediaInfo,key:ByteArray):ByteArray {
        val sink=ByteArrayOutputStream(info.size)
        for(i in 0 until info.count) {
            val r=ref(info,i)
            val meta=AttachmentStore.read(File(dir,r.id.toString()),key,r,sink)
            require(meta.name==info.name && meta.mime==info.mime && sink.size()<=info.size)
        }
        return sink.toByteArray().also {check(it.size==info.size && ReplyFrame.id(it)==info.digest)}
    }
}
