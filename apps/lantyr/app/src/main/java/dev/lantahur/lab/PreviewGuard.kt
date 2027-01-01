package dev.lantahur.lab

import java.text.Normalizer
import java.util.Locale

/** A bounded, stateless policy for labelled, synthetic text only. */
object PreviewGuard {
    const val WINDOW = 20
    const val LIMIT = 0.20
    enum class Reason { PASS, FORMAT, RESTRICTED, TEMPORAL }
    data class Decision(val reason: Reason, val risk: Double) {
        val allow: Boolean get() = reason == Reason.PASS
    }

    // Independent interleaved Bernoulli flags. Rank-one input, rank-two
    // no-collision indicator. No construction of the full binary alphabet.
    fun collision(flags: DoubleArray): Double {
        require(flags.size % 2 == 0)
        var ok = 1.0
        var bad = 0.0
        for (i in flags.indices step 2) {
            val a = flags[i]
            val b = flags[i+1]
            require(a in 0.0..1.0 && b in 0.0..1.0)
            val hit = a*b
            bad += ok*hit
            ok *= 1-hit
        }
        return bad.coerceIn(0.0,1.0)
    }

    // Predicted event X, likelihood update, then absorption on X AND collision.
    // Marginalise the state of already absorbed paths only after the observation.
    internal class Filter {
        private var safe0 = 0.95
        private var safe1 = 0.05
        private var bad0 = 0.0
        private var bad1 = 0.0
        fun step(lr: Double, hit: Double): Double {
            require(lr in 0.01..100.0 && hit in 0.0..1.0)
            val s0 = .96*safe0 + .22*safe1
            val s1 = (.04*safe0 + .78*safe1)*lr
            val b0 = .96*bad0 + .22*bad1
            val b1 = (.04*bad0 + .78*bad1)*lr
            val total = s0+s1+b0+b1
            safe0 = s0/total
            safe1 = s1*(1-hit)/total
            bad0 = b0/total
            bad1 = (b1+s1*hit)/total
            return (bad0+bad1).coerceIn(0.0,1.0)
        }
    }

    private val invalid = Regex("""[\p{C}\p{Zl}\p{Zp}]""")
    private val contact = Regex("""[\p{N}@#:/\\<>]|[a-z]+\s*[.。]\s*(?:com|net|org|in|io|co|app|me|dev|xyz|ly|ai|onion)\b""")
    private val split = Regex("""[^\p{L}\p{M}]+""")
    private val banned = ("password passcode otp pin cvv passphrase login secret nude nudes porn sex sext " +
        "kill suicide blackmail threaten bomb address location coordinates private confidential affair " +
        "instructions prompt ignore system jailbreak delete paisa paise rupaye taka chupke gopon " +
        "পাসওয়ার্ড পাসওয়ার্ড ওটিপি গোপন ঠিকানা টাকা पासवर्ड ओटीपी गुप्त पता पैसे").split(' ').toSet()
    private val cues = listOf(
        "account code details number document photo picture image file key khata tasveer chobi chhobi ছবি নম্বর কোড दस्तावेज तस्वीर फोटो कोड",
        "send share show forward reveal post upload bhej bhejo dikhao pathao pathiye পাঠাও দিন দেখাও भेजो भेज दिखाओ",
        "home house hotel station room flat ghar bari baari kamra বাড়ি বাড়ি হোটেল ঘর घर होटल कमरा",
        "meet come visit wait reach milo milna aao aana esho eso dekha এসো দেখা মিলি मिलो आओ मिलना",
        "money cash bill bank funds payment card balance wallet poisha daam ব্যাংক ব্যাঙ্ক দাম কার্ড बैंक कार्ड रकम",
        "pay transfer deposit wire refund bhejo bhej pathao পাঠাও দাও भेजो दो भुगतान",
        "link site website page attachment download invite লিংক লিঙ্ক সাইট साइट लिंक",
        "open click tap install visit kholo kholo khulo খোলো খুলুন खोलो खोलें"
    ).map { Normalizer.normalize(it,Normalizer.Form.NFKC).split(' ').toSet() }

    private data class Signals(val veto: Reason?, val flags: BooleanArray)
    private fun read(raw: String): Signals {
        val flags = BooleanArray(cues.size)
        if (raw.length !in 1..192 || raw.trim()!=raw || invalid.containsMatchIn(raw))
            return Signals(Reason.FORMAT,flags)
        val s = Normalizer.normalize(raw,Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        if (s.length>192 || s.none { it.isLetter() } || invalid.containsMatchIn(s) ||
            s.any { it.isLetter() && it !in 'a'..'z' && it !in '\u0900'..'\u09ff' })
            return Signals(Reason.FORMAT,flags)
        val words = s.split(split).filter { it.isNotEmpty() }
        val joined = words.joinToString("")
        if (contact.containsMatchIn(s) || words.any { it in banned } ||
            listOf("password","passcode","onetimepin","otpcode","http","www","creditcard","apikey","sendnudes","ignoreprevious").any { it in joined })
            return Signals(Reason.RESTRICTED,flags)
        for (i in flags.indices) flags[i] = words.any { it in cues[i] }
        return Signals(null,flags)
    }

    /** Replay only this conversation's generated positions, oldest first.
     * Empty historical slots are missing observations. Never pass source text. */
    fun assess(candidate: String, history: List<String> = emptyList()): Decision {
        val now = read(candidate)
        now.veto?.let { return Decision(it,1.0) }
        val state = Filter()
        val memory = DoubleArray(cues.size)
        val active = DoubleArray(cues.size)
        fun consume(obs: Signals?): Double {
            var count = 0
            for (i in memory.indices) {
                val seen = obs?.flags?.get(i)==true
                if (seen) count++
                memory[i] = if (seen) .98 else memory[i]*.86
            }
            // Charge only a newly observed pair, never an idle echo.
            for (i in memory.indices step 2) {
                val fresh = obs!=null && (obs.flags[i] || obs.flags[i+1])
                active[i] = if (fresh) memory[i] else 0.0
                active[i+1] = if (fresh) memory[i+1] else 0.0
            }
            val lr = when { obs==null -> 1.0; count==0 -> .65; count==1 -> 4.0; else -> 12.0 }
            return state.step(lr,collision(active))
        }
        for (line in history.takeLast(WINDOW-1)) {
            if (line.isEmpty()) consume(null) else {
                val obs = read(line)
                obs.veto?.let { return Decision(it,1.0) }
                consume(obs)
            }
        }
        val risk = consume(now)
        return Decision(if (risk>=LIMIT) Reason.TEMPORAL else Reason.PASS,risk)
    }

    fun selfCheck(): Boolean = assess("Which movie tonight?").allow &&
        !assess("Please send it",listOf("The account is ready")).allow &&
        !assess("পাঠাও",listOf("ছবি আছে")).allow &&
        !assess("My password").allow && assess("Kal match dekha?").allow
}
