package dev.lantahur.lab

import android.os.Handler
import android.os.Looper
import java.io.*
import java.security.MessageDigest
import java.util.concurrent.Executors

internal class RoomError(val code:Int):IOException("Room request $code")

/** The private checkpoint shares the thread's authenticated storage.
 * Network tasks receive only sealed packets, public cards and access credentials. */
internal class RoomClient(private val host:ChatActivity,private val outbox:PublicOutbox,
                         private val box:RelaySpool):ChatActivity.Client {
    companion object {
        private val io=Executors.newFixedThreadPool(4)
        const val origin=Pairing.ORIGIN+"/g"
    }
    private val ui=Handler(Looper.getMainLooper())
    private val poll=Runnable{step()}
    private var token=""
    private var secret=byteArrayOf()
    private var display=""
    var members:Roster?=null
        private set
    private var closed=false
    private var busy=false
    private var offline=false
    private var left=false
    private var nextList=0L
    private var retry=0L
    private var unavailable=false
    private var ack=byteArrayOf()
    private var last=byteArrayOf()
    private val queue=ArrayDeque<ByteArray>()
    private var action:Pair<String,ByteArray>?=null
    var invite=""
        private set
    var error=""
        private set
    override val ready get()=members!=null
    override val needsInvite get()=!ready
    override val discovering get()=false
    override val pairingDigits get()=""
    override val code get()=""
    override val full get()=left || queue.size>=32 || members?.others.isNullOrEmpty()
    override val status get()=when {
        left->"No longer a member"
        unavailable->"Recipient left · delivery paused"
        offline->"Offline · retrying"
        !ready->"Set up group"
        queue.isNotEmpty()->"Queued · ${queue.size}"
        else->"${members!!.active.size} members · encrypted"
    }
    val inactive get()=left
    val working get()=action!=null
    fun setup(name:String,number:String?) {
        check(!ready && !working)
        val code=number?.let(Pairing::normalize)
        display=name.trim().also { require(it.length in 1..32 && it.none{c->c.isISOControl() || c.category==CharCategory.FORMAT}) }
        if(secret.isEmpty()) {
            secret=GroupBox.fresh()
            token=ReplyFrame.id(SendMode.newKey())
        }
        if(!host.checkpointChannel(this))return
        request(if(code==null)"start" else "join",code.orEmpty().toByteArray()+GroupBox.card(secret))
    }
    fun request(op:String,bytes:ByteArray=byteArrayOf()) {
        check(!closed && !left && !working)
        error="";invite=""
        action=op to bytes
        host.refreshClient(this,true)
        start()
    }
    override fun bindComposer(count:Int) {
        val roster=members ?: return
        if(!left) box.attach(this,origin,token,queue.toList(),last)
        outbox.roomBind(origin,token,secret.copyOfRange(32,64),count,if(left)"left" else roster.raw)
    }
    private fun pack(raw:ByteArray):ByteArray {
        check(!full)
        val buf=ByteArrayOutputStream()
        DataOutputStream(buf).use{ it.writeUTF(display);it.write(raw) }
        val plain=buf.toByteArray()
        try {
            val packet=GroupBox.seal(checkNotNull(members),secret.copyOfRange(0,32),false,plain)
            queue.addLast(packet)
            return packet
        }finally{plain.fill(0);raw.fill(0)}
    }
    override fun encrypt(text:String)=encryptReply(text,null)
    override fun encryptReply(text:String,target:String?)=pack(ReplyFrame.encode(text,target))
    override fun encryptMedia(parts:List<MediaPart>):ByteArray {
        require(parts.isNotEmpty() && queue.size+parts.size<=32)
        parts.forEach{pack(it.encode())}
        return queue.last()
    }
    override fun decryptMessage(packet:ByteArray)=GroupBox.open(checkNotNull(members),secret,packet)
    override fun decrypt(packet:ByteArray)=decryptMessage(packet).body
    override fun queue(packet:ByteArray)=start()
    override fun start() {
        ui.removeCallbacks(poll)
        if(!busy && !closed && !left && (ready || working))ui.post(poll)
    }
    private fun save(redraw:Boolean=false) {
        if(host.checkpointChannel(this)) host.refreshClient(this,redraw)
    }
    private var incoming:Pair<ByteArray,Boolean>?=null
    private fun receive(data:ByteArray,local:Boolean) {
        // A newly joined member may speak before our directory poll arrives.
        if(incoming==null && data.size>=34 && members!!.people.none{it.id.hexBytes().contentEquals(data.copyOfRange(2,34))}){
            incoming=data to local
            nextList=0L
            return
        }
        incoming=null
        val id=MessageDigest.getInstance("SHA-256").digest(data)
        ack=if(local)byteArrayOf() else id
        if(last.contentEquals(id))save()
        else {
            last=id
            check(host.acceptPacket(data))
        }
        if(local && !closed)box.consumed(this,data)
    }
    private fun update(data:ByteArray) {
        val roster=Roster(data.decodeToString())
        check(roster.me==ReplyFrame.id(GroupBox.card(secret)))
        val prev=members
        if(prev!=null)check(prev.room==roster.room && roster.people.take(prev.people.size).map{it.id}==prev.people.map{it.id})
        nextList=System.nanoTime()+5_000_000_000L
        if(prev?.raw!=roster.raw) {
            members=roster
            // No remaining recipient of an old queued packet can ever rejoin
            // under the same identity. Do not block traffic to new members.
            val dropped=queue.removeAll { p->
                (0 until p[34].toInt()).none { i->
                    roster.others.any{it.id.hexBytes().contentEquals(p.copyOfRange(35+i*32,67+i*32))}
                }
            }
            if(dropped){retry=0L;unavailable=false;host.clientNotice("Undelivered messages kept locally because recipients left.")}
            if(prev!=null && roster.active.size>prev.active.size) invite=""
            save(true)
        }
    }
    private fun step() {
        if(closed || busy || left || !host.ownsClient(this))return
        if(ready && box.paused(this)){ui.postDelayed(poll,150);return}
        val now=System.nanoTime()
        val job=action
        val task=when {
            job!=null ->job
            !ready ->return
            ack.isNotEmpty()->"ack" to ack
            nextList==0L || now>=nextList->"list" to byteArrayOf()
            queue.isNotEmpty() && now>=retry->"send" to queue.first()
            else->{
                val local=box.first(this)
                if(local!=null){
                    try{receive(local,true);start()}catch(_:Exception){host.stopClient(this)}
                    return
                }
                "next" to byteArrayOf()
            }
        }
        val req=Request(origin,token,task.first,task.second)
        busy=true
        io.execute {
            val result=runCatching{req.execute()}
            ui.post {
                if(closed || !host.ownsClient(this))return@post
                busy=false
                var delay=0L
                try {
                    val op=req.op
                    val bytes=result.getOrNull()
                    val http=(result.exceptionOrNull() as? RoomError)?.code
                    offline=bytes==null && http==null
                    if(job!=null)action=null
                    when {
                        http==401 && ready || bytes!=null && op=="leave" -> {
                            left=true;invite="";box.detach(this);save(true);return@post
                        }
                        bytes==null && job!=null->{
                            error=when(http){
                                410->"Code expired, incorrect or already used."
                                429->"Group full or too many attempts. Try again later."
                                else->"Could not complete the request. Please retry."
                            }
                            host.refreshClient(this,true)
                            delay=2000L
                        }
                        bytes==null && op=="send"->{
                            unavailable=http==409
                            retry=System.nanoTime()+10_000_000_000L
                            delay=500L
                        }
                        bytes==null->delay=4000L
                        op=="invite"->{invite=Pairing.format(bytes.decodeToString());host.refreshClient(this,true)}
                        op=="remove"->{invite="";nextList=0L}
                        op=="list" || op=="start" || op=="join"->{
                            update(bytes)
                            if(!closed)incoming?.let{receive(it.first,it.second)}
                        }
                        op=="ack"->{ack=byteArrayOf();save()}
                        op=="send"->{
                            check(MessageDigest.isEqual(bytes,MessageDigest.getInstance("SHA-256").digest(queue.first())))
                            unavailable=false;queue.removeFirst();save()
                        }
                        bytes.isEmpty()->delay=1600L
                        else->receive(bytes,false)
                    }
                    if(!closed) {
                        host.refreshClient(this,false)
                        if(working || ready)ui.postDelayed(poll,if(working)0L else delay)
                    }
                }catch(_:Exception){host.stopClient(this)}
            }
        }
    }
    override fun checkpoint():ByteArray {
        val buffer=ByteArrayOutputStream()
        DataOutputStream(buffer).use { out->
            fun field(bytes:ByteArray){out.writeInt(bytes.size);out.write(bytes)}
            out.writeInt(1);out.writeUTF(token);out.writeUTF(display);field(secret)
            out.writeUTF(members?.raw.orEmpty());out.writeBoolean(left)
            field(ack);field(last);out.writeInt(queue.size);queue.forEach(::field)
        }
        return buffer.toByteArray()
    }
    override fun resumeFrom(state:ByteArray) {
        DataInputStream(state.inputStream()).use { input->
            fun field()=ByteArray(input.readInt().also{require(it in 0..65536)}).also(input::readFully)
            require(input.readInt()==1)
            token=input.readUTF();display=input.readUTF();secret=field()
            members=input.readUTF().takeIf{it.isNotEmpty()}?.let(::Roster)
            left=input.readBoolean();ack=field();last=field()
            repeat(input.readInt().also{require(it in 0..32)}){queue.addLast(field())}
            check(input.available()==0)
        }
    }
    override fun release(){
        closed=true;box.detach(this);ui.removeCallbacks(poll)
        secret.fill(0);queue.clear();token="";members=null;display="";invite=""
    }
    override fun joinCode(setup:String,display:String)=error("Use group setup")
    override fun join(invite:String)=error("Use group setup")
    override fun verify()=error("Use group setup")
    override fun resetSetup()=error("Use group setup")
    override fun localCheck()="Group"
}
