package dev.lantahur.lab

import java.util.Base64

/** Live synthetic probe for Linux. Python supplies only inference. The app selects and checks each turn. */
fun main(args: Array<String>) {
    val seeds=listOf("Did you catch the match?", "Only the last few overs.", "That catch at the boundary!",
        "I thought it was a six", "Same. Watched the replay twice.", "Perfect timing.")
    for (lang in args.map { it.toInt() }) {
        val plan=mutableListOf<Temporal.Plan>()
        val visible=mutableListOf<String>()
        for(i in 1..22) {
            val quote=if(i==22) 20 else 0
            val row=Temporal.select(plan,i%2==0,"Sample $i?",quote) { "Sample $it?" }
            plan+=row
            if(i<20) { visible+=seeds[(i-1)%6]; continue }
            val prompt=Temporal.prompt(lang,plan,visible)
            check("Sample" !in prompt)
            if (i==21) check(row.kept.isEmpty() && visible[19] !in prompt)
            if (i==22) check(row.link==20 && row.kept==listOf(20,21))
            var accepted=""
            for(trial in 0..1) {
                val code=Base64.getEncoder().encodeToString(prompt.toByteArray())
                println("RUN $lang $i ${510000+(i-1)*2+trial} $code")
                System.out.flush()
                val result=String(Base64.getDecoder().decode(readln()),Charsets.UTF_8).trim()
                if (Temporal.allowed(result,lang,visible)) { accepted=result; break }
            }
            visible+=accepted
            println("GATE language=$lang message=$i accepted=${accepted.isNotEmpty()} selected=${row.kept}")
        }
    }
}
