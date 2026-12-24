package dev.lantahur.lab

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.*
import java.nio.file.Files
import java.util.UUID

/** An immutable encrypted object. The caller retains its reference in a private index. */
internal object AttachmentStore {
    data class Ref(val vault: UUID, val thread: UUID, val id: UUID = UUID.randomUUID()) {
        fun aad() = "lantahur/attachment/v1/$vault/$thread/$id".toByteArray(Charsets.UTF_8)
    }
    data class Metadata(val name: String, val mime: String, val size: Long)

    private fun stream(key: ByteArray): AesGcmHkdfStreaming {
        require(key.size == 32)
        return AesGcmHkdfStreaming(key, "HmacSha256", 32, 4096, 0)
    }

    // The staging directory must be private. No plaintext file is created.
    fun seal(dir: File, key: ByteArray, ref: Ref, meta: Metadata, source: InputStream): File {
        require(meta.size >= 0)
        val target = File(dir, ref.id.toString())
        val part = File.createTempFile("enc", ".part", dir)
        try {
            part.outputStream().use { raw ->
                DataOutputStream(stream(key).newEncryptingStream(raw, ref.aad())).use { out ->
                    out.writeUTF(meta.name)
                    out.writeUTF(meta.mime)
                    out.writeLong(meta.size)
                    if (source.copyTo(out, 65536) != meta.size) throw EOFException()
                }
            }
            Files.move(part.toPath(), target.toPath())
            return target
        } finally {
            part.delete()
        }
    }

    // Only pass a private, discardable sink. On error even an authenticated prefix
    // is incomplete. Never expose it as a completed file before this returns.
    fun read(blob: File, key: ByteArray, ref: Ref, sink: OutputStream): Metadata {
        return blob.inputStream().use { raw ->
            DataInputStream(stream(key).newDecryptingStream(raw, ref.aad())).use { input ->
                val meta = Metadata(input.readUTF(), input.readUTF(), input.readLong())
                if (meta.size < 0 || input.copyTo(sink, 65536) != meta.size) throw EOFException()
                meta
            }
        }
    }

    const val BLOCK = 256 * 1024

    // Offset is the receiver's confirmed byte count, even after a partial write.
    fun nextBlock(blob: File, confirmed: Long): ByteArray = RandomAccessFile(blob, "r").use { file ->
        require(confirmed in 0..file.length())
        file.seek(confirmed)
        ByteArray(minOf(BLOCK.toLong(), file.length() - confirmed).toInt()).also { file.readFully(it) }
    }
}
