package dev.lantahur.lab

import android.app.Application
import android.os.Handler
import android.os.Looper
import java.io.*
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

class PilotApp : Application(), ChatActivity.Provider {
    internal val outbox by lazy { PublicOutbox(this) }
    override val composer: ChatActivity.Composer get() = outbox
    override fun newClient(host: ChatActivity): ChatActivity.Client = Pilot(host)
}

private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
private val empty = ByteArray(0)

internal class Request(val origin: String, val token: String, val op: String, val data: ByteArray) {
    fun execute(): ByteArray {
        val c = URL("$origin/$op").openConnection() as HttpsURLConnection
        try {
            c.connectTimeout = 5000
            c.readTimeout = 8000
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.requestMethod = "POST"
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.doOutput = true
            c.setFixedLengthStreamingMode(data.size)
            c.outputStream.use { it.write(data) }
            val code = c.responseCode
            if (code == 401 || code == 409) throw SecurityException()
            if (code == 204 && op != "send") return empty
            check((code == 200 && op != "ack") || (code == 201 && op == "send"))
            require(c.contentLength <= 65536)
            val result = ByteArrayOutputStream()
            c.inputStream.use { stream ->
                val chunk = ByteArray(4096)
                while (true) {
                    val n = stream.read(chunk)
                    if (n == -1) break
                    require(result.size() + n <= 65536)
                    result.write(chunk, 0, n)
                }
            }
            require(result.size() > 0 && (c.contentLength < 0 || c.contentLength == result.size()))
            return result.toByteArray()
        } finally { c.disconnect() }
    }
}

// Single-owner state. All Signal operations run in order on the main thread.
// Only detached public cards, encrypted packets and opaque receipts reach the IO executor.
private class Pilot(private val host: ChatActivity) : ChatActivity.Client {
    private enum class Phase { NEW, DISCOVER, COMPARE, WAIT, READY }
    companion object { private val io = Executors.newFixedThreadPool(2) }
    private val ui = Handler(Looper.getMainLooper())
    private var phase = Phase.NEW
    private var outbound=SendMode.newKey()
    private var inbound=empty
    override fun bindComposer(count:Int) {
        if (ready && (queue.isEmpty() || (host.application as PilotApp).outbox.available)) {
            (host.application as PilotApp).outbox.bind(origin,token,outbound,count)
        }
    }
    private var peer: PeerSession? = null
    private var origin = ""
    private var token = ""
    private var initiator = false
    private var local = empty
    private var remote = empty
    private var last = empty
    private var ack = empty
    private val queue = ArrayDeque<ByteArray>()
    private var alive = true
    private var busy = false
    private var failed = false
    private val poll = Runnable { sync() }
    private fun fingerprint(): ByteArray {
        val cards = if (initiator) local + remote else remote + local
        return hash("Lantahur pair v1".toByteArray() + cards)
    }
    override val code get() = if (phase != Phase.COMPARE) "" else fingerprint()
        .take(16).joinToString("") { "%02X".format(it.toInt() and 255) }.chunked(4).joinToString(" ")
    override val ready get() = phase == Phase.READY
    override val needsInvite get() = phase == Phase.NEW
    override val full get() = queue.size >= 32
    override val status get() = when {
        failed -> "Offline · retrying"
        phase == Phase.NEW -> "Set up test chat"
        phase == Phase.DISCOVER -> "Waiting for peer"
        phase == Phase.COMPARE -> "Verify both devices"
        phase == Phase.WAIT -> "Confirming keys"
        queue.isNotEmpty() -> "Queued · ${queue.size}"
        else -> "Paired · encrypted"
    }
    // No live identity, passphrase, invitation or chat history participates in this test.
    override fun localCheck(): String {
        val a = PeerSession("bob")
        val b = PeerSession("alice")
        a.pin(b.publicIdentity())
        b.pin(a.publicIdentity())
        a.initiate(b.publishOnce())
        val ref = java.util.UUID.randomUUID().toString().take(8)
        val q = "Kal dekha korbi? $ref"
        val received = b.receive(a.send(q.toByteArray())).decodeToString()
        check(received == q && !b.hasOneTimeKey())
        val answer = "Haan, milte hain. " + received.takeLast(8)
        val reply = b.send(answer.toByteArray())
        val saved = a.checkpoint()
        val restored = try { PeerSession.resume("bob", saved) } finally { saved.fill(0) }
        val shown = restored.receive(reply).decodeToString()
        check(shown == "Haan, milte hain. $ref")
        try {
            restored.receive(reply)
            error("Unexpected replay")
        } catch (_: org.signal.libsignal.protocol.DuplicateMessageException) { }
        val out=SendMode.newKey()
        val back=SendMode.newKey()
        val guest=SendMode.locked(out,"Visitor $ref")
        val warning=SendMode.open(out,guest) { error("Unexpected private session") }
        check(warning.unverified && warning.body=="Visitor $ref")
        val quote=ReplyFrame.id(guest)
        val response=SendMode.authenticated(back,b.send(ReplyFrame.encode("Acknowledged $ref",quote)))
        val decoded=SendMode.open(back,response) { restored.receive(it) }
        check(decoded==Received("Acknowledged $ref",quote,false))
        check(runCatching { SendMode.open(out,response) { restored.receive(it) } }.isFailure)
        out.fill(0)
        back.fill(0)
        return "Local check passed · $ref\n$WARNING\nLocked message flagged · quoted reply verified\nSession restored · duplicate rejected"
    }

    override fun join(invite: String) {
        check(needsInvite)
        val fields = invite.trim().split("#")
        require(fields.size == 3 && fields[0].matches(Regex("https://[a-z0-9][a-z0-9.-]{1,249}[.][a-z]{2,24}"))) // ORIGIN_RULE
        require(fields[1] in listOf("A","B") && fields[2].matches(Regex("[a-f0-9]{64}")))
        initiator = fields[1] == "A"
        origin = fields[0]
        token = fields[2]
        val p = PeerSession("contact")
        local = if (initiator) p.publicIdentity() else p.publishOnce()
        peer = p
        phase = Phase.DISCOVER
        saveAndShow()
    }
    private fun pin() {
        val key = if (initiator) {
            require(remote.size in 1500..4096 && remote[0].toInt() == 1 &&
                remote[5].toInt() == 0 && remote[6].toInt() == 33)
            remote.copyOfRange(7,40)
        } else remote.also { require(it.size == 33) }
        checkNotNull(peer).pin(key)
    }
    override fun verify() {
        check(phase == Phase.COMPARE)
        pin()
        if (initiator) {
            val p = checkNotNull(peer)
            p.initiate(remote)
            queue.addLast(p.send(SendMode.proof(1,fingerprint(),outbound)))
        }
        phase = Phase.WAIT
        saveAndShow()
    }
    private fun saveAndShow() {
        if (host.checkpointChannel(this)) {
            host.refreshClient(this, true)
            start()
        }
    }
    override fun encrypt(text: String) = encryptReply(text,null)
    override fun encryptReply(text: String, target: String?): ByteArray {
        check(ready && !full)
        val raw = ReplyFrame.encode(text,target)
        return try { SendMode.authenticated(outbound,checkNotNull(peer).send(raw)).also { queue.addLast(it) } }
        finally { raw.fill(0) }
    }
    override fun queue(packet: ByteArray) { start() }
    override fun decrypt(packet: ByteArray) = decryptMessage(packet).body
    override fun decryptMessage(packet: ByteArray): Received {
        check(ready)
        return SendMode.open(inbound,packet) { checkNotNull(peer).receive(it) }
    }
    private fun receive(data: ByteArray) {
        val id = hash(data)
        // ACKs can only follow a durable copy of the same ciphertext digest.
        if (last.contentEquals(id)) {
            ack = id
            return
        }
        if (phase == Phase.WAIT) {
            val p = checkNotNull(peer)
            val proof = p.receive(data)
            try { inbound=SendMode.acceptProof(if(initiator) 2 else 1,fingerprint(),proof) }
            finally { proof.fill(0) }
            if (!initiator) queue.addLast(p.send(SendMode.proof(2,fingerprint(),outbound)))
            phase = Phase.READY
            last = id
            ack = id
            saveAndShow()
        } else {
            check(ready)
            last = id
            ack = id
            // If persistence or authentication fails, abandon all in-memory changes.
            check(host.acceptPacket(data))
        }
    }
    override fun start() {
        ui.removeCallbacks(poll)
        if (alive && !busy) ui.post(poll)
    }
    private fun sync() {
        if (busy || !alive || needsInvite || phase == Phase.COMPARE) return
        val req = when {
            phase == Phase.DISCOVER -> Request(origin, token, "pair", local)
            ack.isNotEmpty() -> Request(origin, token, "ack", ack)
            queue.isNotEmpty() -> Request(origin,
                if(queue.first()[0].toInt()==7) SendMode.sendToken(token) else token,"send",queue.first())
            else -> Request(origin, token, "next", empty)
        }
        busy = true
        io.execute {
            val result = runCatching { req.execute() }
            ui.post {
                if (!alive || !host.ownsClient(this)) return@post
                busy = false
                val data = result.getOrNull()
                failed = data == null
                var delay = 0L
                try {
                    when {
                        result.exceptionOrNull() is SecurityException -> {
                            if (phase == Phase.DISCOVER) {
                                resetSetup()
                                host.clientNotice("Invite rejected. Check the address and code.")
                            } else host.stopClient(this)
                            return@post
                        }
                        data == null -> delay = 5000L
                        req.op == "ack" -> {
                            ack = empty
                            if (!host.checkpointChannel(this)) return@post
                        }
                        req.op == "send" -> {
                            require(MessageDigest.isEqual(hash(queue.first()), data))
                            queue.removeFirst()
                            if (!host.checkpointChannel(this)) return@post
                        }
                        data.isEmpty() -> delay = if (queue.isEmpty()) 1800L else 0L
                        req.op == "pair" -> {
                            require(if (initiator) data.size in 1500..4096 else data.size == 33)
                            remote = data
                            phase = Phase.COMPARE
                            saveAndShow()
                            return@post
                        }
                        else -> receive(data)
                    }
                    if (alive) {
                        host.refreshClient(this, false)
                        ui.removeCallbacks(poll)
                        ui.postDelayed(poll, delay)
                    }
                } catch (_: Exception) { host.stopClient(this) }
            }
        }
    }
    override fun resetSetup() {
        check(phase == Phase.DISCOVER || phase == Phase.COMPARE)
        // Replace the entire client so stale HTTP callbacks cannot cross a reset.
        phase = Phase.NEW
        if (host.checkpointChannel(this)) host.cancelClient(this)
    }
    override fun release() {
        alive = false
        ui.removeCallbacks(poll)
        inbound.fill(0)
        outbound.fill(0)
        peer = null
        queue.clear()
        token = ""
    }
    override fun checkpoint(): ByteArray {
        if (needsInvite) return byteArrayOf(1)
        val p = checkNotNull(peer)
        val established = p.established()
        val keys = if (established) p.checkpoint() else p.pendingKeys()
        val buf = ByteArrayOutputStream()
        try {
            DataOutputStream(buf).use { out ->
                fun part(a: ByteArray) { out.writeInt(a.size); out.write(a) }
                out.writeByte(3)
                out.writeUTF(phase.name)
                out.writeUTF(origin)
                out.writeUTF(token)
                out.writeBoolean(initiator)
                out.writeBoolean(established)
                part(local)
                part(remote)
                part(last)
                part(ack)
                out.writeInt(queue.size)
                queue.forEach { part(it) }
                part(outbound)
                part(inbound)
                part(keys)
            }
            return buf.toByteArray()
        } finally { keys.fill(0) }
    }
    override fun resumeFrom(state: ByteArray) {
        if (state.contentEquals(byteArrayOf(1))) return
        DataInputStream(ByteArrayInputStream(state)).use { input ->
            fun part(limit: Int): ByteArray {
                val n = input.readInt()
                require(n in 0..minOf(limit, input.available()))
                return ByteArray(n).also { input.readFully(it) }
            }
            require(input.readUnsignedByte() == 3)
            phase = Phase.valueOf(input.readUTF())
            origin = input.readUTF()
            token = input.readUTF()
            initiator = input.readBoolean()
            val established = input.readBoolean()
            local = part(4096)
            remote = part(4096)
            last = part(32)
            ack = part(32)
            val n = input.readInt()
            require(n in 0..32)
            repeat(n) { queue.addLast(part(65536)) }
            outbound=part(32)
            inbound=part(32)
            require(outbound.size==32 && inbound.size==(if(ready) 32 else 0))
            val keys = part(524288)
            try {
                require(input.available() == 0)
                peer = if (established) PeerSession.resume("contact", keys)
                    else PeerSession.restorePending("contact", keys)
                if (!established && phase == Phase.WAIT) pin()
            } finally { keys.fill(0) }
        }
    }
}
