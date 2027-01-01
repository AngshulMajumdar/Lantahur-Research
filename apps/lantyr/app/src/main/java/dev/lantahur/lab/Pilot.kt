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
    val contacts by lazy { ContactBook(this) }
    private val mailboxes=mutableMapOf<ContactId,RelaySpool>()
    @Synchronized fun mailbox(id:ContactId)=mailboxes.getOrPut(id){ RelaySpool(this,id) }
    private val outboxes = mutableMapOf<ContactId,PublicOutbox>()
    @Synchronized override fun composerFor(id: ContactId): ChatActivity.Composer =
        outboxes.getOrPut(id) { PublicOutbox(this,id) }
    override fun newClient(host: ChatActivity, id: ContactId): ChatActivity.Client =
        if(contacts.all().any{it.id==id && it.group}) RoomClient(host, composerFor(id) as PublicOutbox,mailbox(id))
        else Pilot(host, composerFor(id) as PublicOutbox,mailbox(id))
}

private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
private val empty = ByteArray(0)

internal class RelayLimit : java.io.IOException("Relay limit")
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
            if (origin.endsWith("/g") && code>=400) throw RoomError(code)
            if (code == 429) throw RelayLimit()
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
private class Pilot(private val host: ChatActivity, private val outbox: PublicOutbox, private val mailbox:RelaySpool) : ChatActivity.Client {
    private enum class Phase { NEW, DISCOVER, COMPARE, WAIT, READY }
    companion object { private val io = Executors.newFixedThreadPool(2) }
    private val ui = Handler(Looper.getMainLooper())
    private var phase = Phase.NEW
    private var outbound=SendMode.newKey()
    private var inbound=empty
    // Stage a fresh session inside the encrypted checkpoint. The old ratchet
    // survives cancellation, expiry, process death and a trip to the share sheet.
    private var priorPair:ByteArray?=null
    private var switching=false
    private var generation=0L
    override val repairing get()=priorPair!=null
    private fun blank() {
        generation++
        ui.removeCallbacks(poll)
        mailbox.detach(this)
        peer=null
        busy=false;failed=false;retrySendAt=null
        phase=Phase.NEW
        queue.clear();last=empty;ack=empty;local=empty;remote=empty
        inbound.fill(0);outbound.fill(0)
        inbound=empty;outbound=SendMode.newKey()
        token="";origin="";initiator=false;numeric=false;pairingDigits=""
    }
    override fun beginRepair() {
        check(ready && !repairing && alive && host.ownsClient(this))
        priorPair=checkpoint()
        blank()
        saveAndShow()
    }
    override fun cancelRepair() {
        check(repairing && !ready && alive && host.ownsClient(this))
        val saved=checkNotNull(priorPair)
        priorPair=null
        blank()
        try { restore(saved) } finally {saved.fill(0)}
        check(ready)
        saveAndShow()
    }
    override fun bindComposer(count:Int) {
        if(repairing) { outbox.suspendPair(true);return }
        if(ready && switching) {
            // A READY checkpoint was persisted first. Retrying this after an
            // interrupted disk write must not clear the new inbox or newer sends.
            mailbox.replacePair(this,origin,token)
            outbox.replacePair(origin,token,outbound,count)
            switching=false
        }
        if(ready)outbox.suspendPair(false)
        if (ready) mailbox.attach(this,origin,token,queue.toList(),last)
        if (ready && (queue.isEmpty() || outbox.available)) {
            outbox.bind(origin,token,outbound,count)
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
    private var retrySendAt:Long?=null
    private fun sendDue()=retrySendAt?.let { System.nanoTime()-it>=0L } ?: true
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
        retrySendAt!=null -> "Relay limit · queued ${queue.size}"
        phase == Phase.NEW -> "Connect this chat"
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

    private var numeric=false
    override var pairingDigits=""
        private set
    override val discovering get()=phase==Phase.DISCOVER
    override fun joinCode(setup:String,display:String) {
        check(needsInvite)
        require(if(setup.contains("#A#")) display.matches(Regex("[0-9]{8}")) else display.isEmpty())
        numeric=true
        pairingDigits=display
        join(setup)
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
    override fun encryptMedia(parts:List<MediaPart>):ByteArray {
        require(ready && parts.isNotEmpty() && queue.size+parts.size<=32)
        check(parts.size==parts.first().info.count)
        for((index,part) in parts.withIndex()) {
            require(index==part.index && part.info==parts.first().info)
            val plain=part.encode()
            try { queue.addLast(SendMode.authenticated(outbound,checkNotNull(peer).send(plain))) }
            finally {plain.fill(0)}
        }
        return queue.last()
    }
    override fun queue(packet: ByteArray) { start() }
    override fun decrypt(packet: ByteArray) = decryptMessage(packet).body
    override fun decryptMessage(packet: ByteArray): Received {
        check(ready)
        return SendMode.open(inbound,packet) { checkNotNull(peer).receive(it) }
    }
    private fun receive(data: ByteArray, collected:Boolean=false) {
        val id = hash(data)
        // ACKs can only follow a durable copy of the same ciphertext digest.
        if (last.contentEquals(id)) {
            ack = if(collected) empty else id
            return
        }
        if (phase == Phase.WAIT) {
            val p = checkNotNull(peer)
            val proof = p.receive(data)
            try { inbound=SendMode.acceptProof(if(initiator) 2 else 1,fingerprint(),proof) }
            finally { proof.fill(0) }
            if (!initiator) queue.addLast(p.send(SendMode.proof(2,fingerprint(),outbound)))
            if(repairing) {priorPair?.fill(0);priorPair=null;switching=true}
            phase = Phase.READY
            last = id
            ack = if(collected) empty else id
            saveAndShow()
        } else {
            check(ready)
            last = id
            ack = if(collected) empty else id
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
        if (ready) {
            if(mailbox.paused(this)) { ui.postDelayed(poll,150);return }
            if(ack.isEmpty() && (queue.isEmpty() || !sendDue())) {
                try {
                    val local=mailbox.first(this)
                    if(local!=null) {
                        receive(local,true)
                        mailbox.consumed(this,local)
                        start()
                        return
                    }
                } catch(_:Exception) { host.stopClient(this); return }
            }
        }
        val req = when {
            phase == Phase.DISCOVER -> Request(origin, token, "pair", local)
            ack.isNotEmpty() -> Request(origin, token, "ack", ack)
            queue.isNotEmpty() && sendDue() -> Request(origin,
                if(queue.first()[0].toInt()==7) SendMode.sendToken(token) else token,"send",queue.first())
            else -> Request(origin, token, "next", empty)
        }
        busy = true
        val attempt=generation
        io.execute {
            val result = runCatching { req.execute() }
            ui.post {
                if (!alive || attempt!=generation || !host.ownsClient(this)) return@post
                busy = false
                val data = result.getOrNull()
                failed = data == null
                var delay = 0L
                try {
                    when {
                        result.exceptionOrNull() is SecurityException -> {
                            if (phase == Phase.DISCOVER) {
                                resetSetup()
                                host.clientNotice("Pairing expired. Get a new code to try again.")
                            } else if(ready || repairing) {
                                failed=true
                                host.refreshClient(this,false)
                                host.clientNotice(if(ready)"Open chat options to re-pair" else "Start over or cancel re-pairing")
                            } else host.stopClient(this)
                            return@post
                        }
                        ready && req.op=="send" && result.exceptionOrNull() is RelayLimit -> {
                            // Leave the packet in its original position and continue polling inbound.
                            failed=false
                            retrySendAt=System.nanoTime()+30_000_000_000L
                        }
                        data == null -> delay = 5000L
                        req.op == "ack" -> {
                            ack = empty
                            if (!host.checkpointChannel(this)) return@post
                        }
                        req.op == "send" -> {
                            require(MessageDigest.isEqual(hash(queue.first()), data))
                            retrySendAt=null
                            queue.removeFirst()
                            if (!host.checkpointChannel(this)) return@post
                        }
                        data.isEmpty() -> delay = if (queue.isEmpty() || !sendDue()) 1800L else 0L
                        req.op == "pair" -> {
                            require(if (initiator) data.size in 1500..4096 else data.size == 33)
                            remote = data
                            phase = Phase.COMPARE
                            pairingDigits=""
                            if(numeric) verify() else saveAndShow()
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
        check(phase == Phase.DISCOVER || phase == Phase.COMPARE || phase == Phase.WAIT)
        if(repairing){blank();saveAndShow();return}
        // Replace the entire client so stale HTTP callbacks cannot cross a reset.
        phase = Phase.NEW
        if (host.checkpointChannel(this)) host.cancelClient(this)
    }
    override fun release() {
        mailbox.detach(this)
        alive = false
        priorPair?.fill(0);priorPair=null
        ui.removeCallbacks(poll)
        inbound.fill(0)
        outbound.fill(0)
        peer = null
        queue.clear()
        token = ""
        pairingDigits=""
    }
    override fun checkpoint(): ByteArray {
        val active=snapshot()
        val old=priorPair
        if(old==null && !switching)return active
        return try {
            java.nio.ByteBuffer.allocate(5+(old?.size ?: 0)+active.size)
                .put(5.toByte()).putInt(old?.size ?: 0).put(old ?: empty).put(active).array()
        } finally {active.fill(0)}
    }
    private fun snapshot():ByteArray {
        if (needsInvite) return byteArrayOf(1)
        val p = checkNotNull(peer)
        val established = p.established()
        val keys = if (established) p.checkpoint() else p.pendingKeys()
        val buf = ByteArrayOutputStream()
        try {
            DataOutputStream(buf).use { out ->
                fun part(a: ByteArray) { out.writeInt(a.size); out.write(a) }
                out.writeByte(if(numeric && discovering) 4 else 3)
                if(numeric && discovering) out.writeUTF(pairingDigits)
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
        if(state.firstOrNull()?.toInt()!=5) {restore(state);return}
        val buffer=java.nio.ByteBuffer.wrap(state)
        buffer.get()
        val size=buffer.int
        require(size in 0 until buffer.remaining())
        if(size>0)priorPair=ByteArray(size).also{buffer.get(it)}
        val current=ByteArray(buffer.remaining()).also { buffer.get(it) }
        try {restore(current)} finally {current.fill(0)}
        switching=size==0
        require(switching==ready)
    }
    private fun restore(state:ByteArray) {
        if (state.contentEquals(byteArrayOf(1))) return
        DataInputStream(ByteArrayInputStream(state)).use { input ->
            fun part(limit: Int): ByteArray {
                val n = input.readInt()
                require(n in 0..minOf(limit, input.available()))
                return ByteArray(n).also { input.readFully(it) }
            }
            val format=input.readUnsignedByte()
            require(format==3 || format==4)
            numeric=format==4
            if(numeric) pairingDigits=input.readUTF()
            phase = Phase.valueOf(input.readUTF())
            origin = input.readUTF()
            token = input.readUTF()
            initiator = input.readBoolean()
            if(numeric) check(discovering && if(initiator) pairingDigits.matches(Regex("[0-9]{8}")) else pairingDigits.isEmpty())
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
