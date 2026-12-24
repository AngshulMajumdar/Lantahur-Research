package dev.lantahur.lab

import android.content.Context
import dev.lantahur.lab.AttachmentStore.Metadata
import dev.lantahur.lab.AttachmentStore.Ref
import java.io.*
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.UUID

/** Runs on packaged synthetic samples only. No picker, credentials or network. */
object AttachmentChecks {
    fun demo(context: Context): String {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return try { verify(context, key, UUID.randomUUID()) } finally { key.fill(0) }
    }

    // Compare bytes as they arrive, without materialising a plaintext video.
    private class ComparatorSink(val expected: InputStream) : OutputStream() {
        private val buffer = ByteArray(8192)
        private val input = DataInputStream(expected)
        override fun write(b: Int) { check(input.read() == (b and 255)) }
        override fun write(b: ByteArray, off: Int, len: Int) {
            var i = 0
            while (i < len) {
                val n = minOf(len - i, buffer.size)
                input.readFully(buffer, 0, n)
                for (j in 0 until n) check(b[off + i + j] == buffer[j])
                i += n
            }
        }
        fun finish() { check(input.read() == -1) }
    }

    private fun reject(test: () -> Unit) {
        try { test() } catch (_: IOException) { return } catch (_: GeneralSecurityException) { return }
        error("Invalid attachment accepted")
    }

    private fun resume(blob: File, dest: File) {
        check(blob.length() > 2L * AttachmentStore.BLOCK)
        val first = AttachmentStore.nextBlock(blob, 0)
        check(first.size == AttachmentStore.BLOCK)
        dest.writeBytes(first)
        // Disconnect partway through a second block and discard sender progress.
        val second = AttachmentStore.nextBlock(blob, dest.length())
        dest.appendBytes(second.copyOf(713))
        while (dest.length() < blob.length()) {
            val chunk = AttachmentStore.nextBlock(blob, dest.length())
            check(chunk.size == AttachmentStore.BLOCK || dest.length() + chunk.size == blob.length())
            dest.appendBytes(chunk)
        }
        check(AttachmentStore.nextBlock(blob, dest.length()).isEmpty())
        blob.inputStream().use { original ->
            val exact = ComparatorSink(original)
            dest.inputStream().use { it.copyTo(exact) }
            exact.finish()
        }
    }

    @JvmStatic fun verify(context: Context, key: ByteArray, vault: UUID): String {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "test").toFile()
        val thread = UUID.randomUUID()
        val results = mutableListOf<String>()
        val discard = object : OutputStream() {
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) {}
        }
        try {
            var previous: File? = null
            for ((ext, mime) in listOf("png" to "image/png", "mp4" to "video/mp4", "pdf" to "application/pdf")) {
                val ref = Ref(vault, thread)
                fun source() = context.assets.open("samples/sample.$ext")
                val length = source().use { it.copyTo(discard) }
                check(length > 0)
                val meta = Metadata("নমুনা-$ext.$ext", mime, length)
                val blob = source().use { AttachmentStore.seal(dir, key, ref, meta, it) }
                check(blob.name == ref.id.toString())
                val received = if (ext == "mp4") File(dir, "received").also { resume(blob, it) } else blob
                source().use {
                    val exact = ComparatorSink(it)
                    check(AttachmentStore.read(received, key, ref, exact) == meta)
                    exact.finish()
                }
                fun invalid(file: File, id: Ref = ref, secret: ByteArray = key) {
                    reject { AttachmentStore.read(file, secret, id, discard) }
                }
                invalid(blob, ref.copy(vault = UUID.randomUUID()))
                invalid(blob, ref.copy(thread = UUID.randomUUID()))
                invalid(blob, ref.copy(id = UUID.randomUUID()))
                invalid(blob, ref, ByteArray(32))
                previous?.let { invalid(it) }
                previous = blob
                val damaged = blob.copyTo(File(dir, "damaged"), overwrite = true)
                RandomAccessFile(damaged, "rw").use { file ->
                    val pos = file.length() / 2
                    file.seek(pos)
                    val bit = file.readUnsignedByte() xor 1
                    file.seek(pos)
                    file.write(bit)
                }
                invalid(damaged)
                blob.copyTo(damaged, overwrite = true)
                RandomAccessFile(damaged, "rw").use { it.setLength(it.length() - 1) }
                invalid(damaged)
                results.add("${ext.uppercase()} · $length bytes matched")
            }
            val failed = Ref(vault, thread)
            reject {
                AttachmentStore.seal(dir, key, failed, Metadata("short", "application/octet-stream", 1),
                    ByteArrayInputStream(ByteArray(0)))
            }
            check(!File(dir, failed.id.toString()).exists())
            check(dir.listFiles()!!.none { it.name.endsWith(".part") })
            results.add("Video resume and rejection checks passed")
            return results.joinToString("\n")
        } finally {
            check(dir.deleteRecursively())
        }
    }
}
