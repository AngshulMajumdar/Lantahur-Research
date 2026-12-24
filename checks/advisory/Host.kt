package dev.lantahur.lab

import android.os.Handler
import java.util.concurrent.TimeUnit
import java.io.File
import kotlin.system.exitProcess

// The preparation script copies Android channel interfaces here. Only UI callbacks are simulated.
class ChatActivity(val root:File) {
    // INTERFACES
    data class Row(val item:Received,val id:String)
    val rows=mutableListOf<Row>()
    var application=PilotApp().apply { noBackupFilesDir=root }
    val composer get()=application.composer
    private var checkpoint:ByteArray?=null
    var current:Client?=null
    val peer get()=checkNotNull(current)
    fun ownsClient(c:Client)=current===c
    fun refreshClient(c:Client,redraw:Boolean) { check(ownsClient(c)) }
    fun clientNotice(message:String):Nothing=error(message)
    fun stopClient(c:Client):Nothing=error("unexpected disconnect")
    fun cancelClient(c:Client):Nothing=error("unexpected cancel")
    fun checkpointChannel(c:Channel):Boolean {
        check(current===c)
        checkpoint=c.checkpoint()
        peer.bindComposer(rows.size)
        return true
    }
    fun acceptPacket(packet:ByteArray):Boolean {
        val id=ReplyFrame.id(packet)
        check(rows.none { it.id==id })
        rows+=Row(peer.decryptMessage(packet),id)
        return checkpointChannel(peer)
    }
    fun send(text:String,reply:String?=null) {
        val data=peer.encryptReply(text,reply)
        rows+=Row(Received(text,reply,false),ReplyFrame.id(data))
        checkpointChannel(peer)
        peer.queue(data)
    }
    fun close() { peer.release(); current=null }
    fun reopen() { application=PilotApp().apply { noBackupFilesDir=root }; composer.pump() }
    fun unlock() {
        current=application.newClient(this)
        checkpoint?.let { peer.resumeFrom(it) }
        for(line in composer.missing(rows.map { it.id })) rows+=Row(Received(line.text,null,true),line.id)
        peer.bindComposer(rows.size)
        peer.start()
    }
}
fun until(condition:()->Boolean) {
    val end=System.nanoTime()+30_000_000_000L
    while(!condition()) {
        check(System.nanoTime()<end) { "event timeout" }
        Handler.events.poll(300,TimeUnit.MILLISECONDS)?.run()
    }
}
fun main(args:Array<String>) {
    try {
        val root=File(args[0])
        val origin=File(root,"origin").readText()
        val a=ChatActivity(File(root,"alice").apply { mkdirs() })
        val b=ChatActivity(File(root,"bob").apply { mkdirs() })
        check(!a.composer.available && !b.composer.available)
        a.unlock();b.unlock()
        check(WARNING in a.peer.localCheck())
        println("PASS one-phone offline self-check")
        for((client,side) in listOf(a to "A",b to "B")) {
            client.peer.join(origin+"#"+side+"#"+File(root,side).readText())
        }
        until { a.peer.code!="" && b.peer.code!="" }
        check(a.peer.code==b.peer.code)
        a.peer.verify(); b.peer.verify()
        until { a.composer.available && b.composer.available }
        println("PASS real HTTPS pairing, matching fingerprints, Signal proofs and send capability")
        val privateText="private-canary-"+java.util.UUID.randomUUID()
        a.send(privateText)
        until { b.rows.size==1 && a.peer.status=="Paired · encrypted" }
        check(b.rows[0].item==Received(privateText,null,false))
        a.close()
        a.reopen()
        val guest="guest-canary-"+java.util.UUID.randomUUID()
        a.composer.send(guest)
        until { b.rows.size==2 && a.composer.lines().single().pending==null }
        val flagged=b.rows.last()
        check(flagged.item==Received(guest,null,true))
        check(a.current==null && a.composer.lines().single().text==guest)
        check(WARNING.contains("Unverified sender"))
        println("PASS locked send received with exact body and unverified status while sender's Signal session absent")
        val response="reply-"+java.util.UUID.randomUUID()
        b.send(response,flagged.id)
        until { b.peer.status=="Paired · encrypted" }
        check(a.current==null && a.rows.size==1)
        a.reopen()
        check(a.composer.lines().single().text==guest)
        for (file in a.root.listFiles()!!) {
            val raw=file.readBytes().toString(Charsets.ISO_8859_1)
            check(listOf(guest,response,privateText,File(root,"A").readText()).none { it in raw })
        }
        a.unlock()
        until { a.rows.size==3 }
        check(a.rows[1]==flagged && a.rows.last().item==Received(response,flagged.id,false))
        a.close();a.unlock()
        check(a.rows.size==3)
        println("PASS reply to flagged packet, private reply stayed queued until unlock, restored send history once")
        b.close();b.reopen()
        b.composer.send("দেখা হবে?")
        b.composer.send("Kal milte hain?")
        until { a.rows.size==5 && b.composer.lines().all { it.pending==null } }
        check(a.rows.takeLast(2).all { it.item.unverified })
        b.unlock()
        check(b.rows.takeLast(2)==a.rows.takeLast(2))
        a.send("after restart")
        until { b.rows.size==6 }
        check(b.rows.last().item==Received("after restart",null,false))
        println("PASS reversed roles, two queued locked sends, ignored both, ordinary Signal delivery resumed")
        val key=SendMode.newKey()
        val msg=SendMode.locked(key,"Hello")
        fun reject(action:()->Unit) { check(runCatching(action).isFailure) }
        for(i in msg.indices) {
            val corrupt=msg.copyOf()
            corrupt[i]=(corrupt[i].toInt() xor 1).toByte()
            reject { SendMode.open(key,corrupt) { error("wrong mode") } }
        }
        reject { SendMode.open(SendMode.newKey(),msg) { error("wrong mode") } }
        reject { SendMode.locked(key," ") }
        reject { SendMode.locked(key,"a".repeat(1001)) }
        reject { SendMode.acceptProof(1,key,SendMode.proof(2,key,key)) }
        val fake=SendMode.authenticated(key,ReplyFrame.encode("claim",null))
        val signer=PeerSession("bob")
        val noSignal=PeerSession("alice")
        signer.pin(noSignal.publicIdentity())
        noSignal.pin(signer.publicIdentity())
        signer.initiate(noSignal.publishOnce())
        noSignal.receive(signer.send("bound".toByteArray()))
        reject { SendMode.open(key,fake) { noSignal.receive(it) } }
        val rows=listOf(Temporal.isolated(1,false))
        val next=Temporal.select(rows,true,"safe",1) { error("private context read") }
        check(next.quote==0 && guest !in Temporal.prompt(0,rows+next,listOf(guest)))
        val state=SendState(origin,"0".repeat(64),key,0,emptyList()).add(guest,1)
        val loaded=SendState.decode(state.encode())
        check(loaded.lines.single().pending!!.contentEquals(state.lines.single().pending!!))
        reject { loaded.missing(listOf("wrong")) }
        reject { loaded.acknowledge("wrong") }
        reject { loaded.copy(count=194).add("beyond",1) }
        println("PASS wrong key, ${msg.size} byte changes, false authentication claim, malformed data, retry identity, queue bounds and AI isolation")
        val store=ThreadStore(b.application)
        val header=ThreadStore.Header(java.util.UUID.randomUUID(),false,ByteArray(105))
        val vault=SendMode.newKey()
        val session=store.session(header,vault,true)
        session.peer=b.peer.checkpoint()
        for ((index,row) in b.rows.withIndex()) {
            val ref=if(row.item.target==null) 0 else b.rows.indexOfFirst { it.id==row.item.target }+1
            session.entries+=ThreadStore.Entry(index in 2..4,row.item.body,100L+index,ref,row.id,row.item.unverified)
        }
        store.save(session,true)
        val expected=session.entries.toList()
        session.close()
        val restored=store.session(checkNotNull(store.header()),vault,false)
        check(restored.entries==expected && restored.entries.count { it.unverified }==3)
        check(restored.entries[8].replyTo==2)
        val dialogue=CoverDialogue(b.application)
        dialogue.sync(restored.entries)
        val planText=b.application.getSharedPreferences("dialogue-v1",0).getString("temporal-plan-v1","")!!
        val plans=planText.lines().map(Temporal::decode)
        check(plans.map { it.act=='U' }==expected.drop(6).map { it.unverified })
        val generated=mutableListOf<String>()
        val candidates=listOf("How was the film?", "Maybe a picnic", "Bring some tea", "", "", "Sounds good")
        for ((index,plan) in plans.withIndex()) {
            val prompt=Temporal.prompt(0,plans,generated)
            check(listOf(guest,privateText,response,"Kal milte hain?","দেখা হবে?",WARNING).none { it in prompt || it in planText })
            check("Maybe a picnic" !in prompt)
            if(index==1) check("How was the film?" !in prompt)
            check(dialogue.commit(CoverDialogue.Candidate(index,plan.encode(),candidates[index])))
            generated+=candidates[index]
        }
        val publicView=CoverDialogue(b.application).bubbles(b.composer.lines()).drop(6)
        check(publicView.map { it.second }==candidates.take(3)+listOf("দেখা হবে?","Kal milte hain?","Sounds good"))
        check(publicView.map { it.first }==expected.drop(6).map { it.mine })
        check(!dialogue.pending())
        println("PASS locked display, exact own sends, isolated guest text, normal reply cover and speaker order using synthetic candidates")
        reject { store.session(header,SendMode.newKey(),false) }
        val file=File(b.root,"thread.v1")
        val bytes=file.readBytes()
        for(text in listOf(privateText,guest,response)) check(text !in bytes.toString(Charsets.ISO_8859_1))
        bytes[bytes.lastIndex]=(bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        reject { store.session(header,vault,false) }
        println("PASS encrypted thread round trip including three flags and reply target, wrong-key and tamper rejection")
        val outFile=File(a.root,"outbox.v3")
        val broken=outFile.readBytes()
        broken[broken.lastIndex]=(broken.last().toInt() xor 1).toByte()
        outFile.writeBytes(broken)
        a.close(); a.reopen(); a.unlock()
        check(!a.composer.available && a.peer.ready)
        reject { a.composer.send("fail closed") }
        println("PASS damaged outbox disables locked sending without blocking private session")
        exitProcess(0)
    } catch (e:Throwable) { e.printStackTrace(); exitProcess(1) }
}
