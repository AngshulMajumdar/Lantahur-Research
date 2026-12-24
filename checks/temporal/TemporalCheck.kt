package dev.lantahur.lab

/** A JVM exercise using the Android selector, prompt builder, reply frames and actual peer sessions. */
fun main(args: Array<String>) {
    var a=PeerSession("bob")
    var b=PeerSession("alice")
    a.pin(b.publicIdentity())
    b.pin(a.publicIdentity())
    a.initiate(b.publishOnce())
    val ids=mutableListOf<String>()
    val rows=mutableListOf<Temporal.Plan>()
    val visible=mutableListOf<String>()
    val secrets=mutableListOf<String>()
    var cases=0
    val samples=listOf("when is it?", "কাল সিনেমা দেখব", "क्या बात है", "asole kal hobe", "kya scene hai?")
    for (i in 1..Temporal.LIMIT) {
        if (i==21 || i==41) {
            a=PeerSession.resume("bob",a.checkpoint())
            b=PeerSession.resume("alice",b.checkpoint())
        }
        val mine=i%2==1
        val quote=when(i) { 22 -> 20; 40 -> 31; 41 -> 1; else -> 0 }
        val target=if (quote==0) null else ids[quote-1]
        val body="CANARY$i ${samples[i%5]}"
        val packet=(if (mine) a else b).send(ReplyFrame.encode(body,target))
        val (text,ref)=ReplyFrame.decode((if (mine) b else a).receive(packet))
        check(text==body && ref==target)
        check(if (ref==null) quote==0 else ids.indexOf(ref)+1==quote)
        ids.add(ReplyFrame.id(packet))
        val start=(i-1)/20*20+1
        for (q in 0 until i) {
            val row=Temporal.select(rows,mine,text,q) { j ->
                check(j in maxOf(i-15,start) until i)
                secrets[j-1]
            }
            check(Temporal.decode(row.encode())==row && "CANARY" !in row.encode())
            check(row.kept.size<=8 && row.kept.all { it==q || it in maxOf(i-15,start) until i })
            check((maxOf(start,i-5) until i).all { it in row.kept })
            if(q>0) check(row.link==q && q in row.kept)
            if(i==start && q==0) check(row.kept.isEmpty())
            cases++
        }
        rows+=Temporal.select(rows,mine,text,quote) { secrets[it-1] }
        val prompt=Temporal.prompt(0,rows,visible)
        check("CANARY" !in prompt)
        if(i==21) check("M20 " !in prompt)
        if(i==22) check("Reply to M20." in prompt && rows.last().kept==listOf(20,21))
        if(i==41) check(rows.last().kept==listOf(1))
        if(i in listOf(20,21,22,41)) {
            println("Message $i · selected ${rows.last().kept} · explicit reply $quote")
            if(args.isNotEmpty()) java.io.File(args[0],"prompt-$i.txt").writeText(prompt)
        }
        visible+=listOf("Movie tonight?", "Bring snacks", "Pick a comedy", "I have popcorn", "Let's start after dinner")[(i-1)%5]
        secrets+=body
    }
    val bad=listOf("", "M1 P: Hello", "P: Hi","http://test.com","www.test.com","123456","my password","a@b","x\nok","<tag>","A ".repeat(18).trim(),"ok\u202ehi","hi")
    for (line in bad) check(!Temporal.allowed(line,0,listOf("Hi!")))
    samples.forEachIndexed { i,t -> check(Temporal.allowed(t,i,emptyList())) }
    for (data in listOf(byteArrayOf(),byteArrayOf(4),byteArrayOf(3,0xff.toByte()),byteArrayOf(4)+ByteArray(65),byteArrayOf(7))) {
        check(runCatching { ReplyFrame.decode(data) }.isFailure)
    }
    check(cases==18915 && ids.toSet().size==194)
    println("PASS · 194 bidirectional libsignal packets · two session restorations per peer · 3 explicit replies")
    println("PASS · $cases selector cases · 194 prompts checked for original-text canary")
    println("PASS · ${bad.size} rejected samples · 5 accepted language fixtures · 5 malformed frames rejected")
}
