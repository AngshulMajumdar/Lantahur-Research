package dev.lantahur.lab

import android.app.job.*
import android.content.*
import android.net.*
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** No Activity, identity, invitation or chat state is needed to set up the local engine. */
class ModelJob : JobService() {
    companion object {
        private const val ID = 40401
        private val executor = Executors.newSingleThreadExecutor()
        private fun prefs(c:Context) = c.getSharedPreferences("local-engine-v1",Context.MODE_PRIVATE)
        private fun output(c:Context) = File(c.noBackupFilesDir,CoverDialogue.MODEL)
        fun partial(c:Context) = File(output(c).path+".part")
        fun ready(c:Context) = output(c).let { it.isFile && it.length()==CoverDialogue.BYTES }
        // A bad complete transfer would otherwise start the whole 3.49 GB file again.
        fun failedVerification(c:Context) = prefs(c).getString("state","")=="invalid"
        fun paused(c:Context) = prefs(c).getBoolean("paused",false) || failedVerification(c)
        fun schedule(c:Context) {
            if (c.applicationContext !is ChatActivity.Provider || ready(c) || paused(c)) return
            val scheduler = c.getSystemService(JobScheduler::class.java) ?: return
            runCatching {
                if (scheduler.getPendingJob(ID)==null) {
                    val info = JobInfo.Builder(ID, ComponentName(c,ModelJob::class.java))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setRequiresStorageNotLow(true)
                        .setBackoffCriteria(30_000L,JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                        .setPersisted(true).build()
                    if (scheduler.schedule(info)!=JobScheduler.RESULT_SUCCESS) prefs(c).edit().putString("state","deferred").apply()
                }
            }.onFailure { prefs(c).edit().putString("state","deferred").apply() }
        }
        fun pause(c:Context, pause:Boolean) {
            prefs(c).edit().putBoolean("paused",pause).remove("state").apply()
            c.getSystemService(JobScheduler::class.java)?.cancel(ID)
            if (!pause) schedule(c)
        }
        fun describe(c:Context):String {
            if (ready(c)) return "Ready on this phone"
            val n=partial(c).length()
            val percent=(100*n/CoverDialogue.BYTES).coerceIn(0,100)
            if (failedVerification(c)) return "File check failed. Setup stopped to avoid another 3.49 GB download."
            if (paused(c)) return "Setup paused · $percent%"
            val missing=(CoverDialogue.BYTES-n).coerceAtLeast(0)+GemmaTransfer.RESERVE
            if (c.noBackupFilesDir.usableSpace<missing) return "Free up space for setup · need ${(missing+999999)/1000000} MB available"
            if (n==CoverDialogue.BYTES) return "Checking download…"
            val net=c.getSystemService(ConnectivityManager::class.java)
            if (net?.activeNetwork==null) return "Waiting for mobile data or Wi-Fi · $percent%"
            return when (prefs(c).getString("state","")) {
                "retry" -> "Connection interrupted · will resume automatically · $percent%"
                "deferred" -> "Android deferred setup · reopen the app to retry"
                else -> "Automatic setup · $percent% of 3.49 GB"
            }
        }
    }

    private class Attempt(params:JobParameters) {
        @Volatile var network:Network? = params.network
        @Volatile var stopped = false
        @Volatile var connection:HttpsURLConnection? = null
    }
    private var current:Attempt? = null
    private val handler=Handler(Looper.getMainLooper())

    override fun onStartJob(params:JobParameters):Boolean {
        if (ready(this) || paused(this)) return false
        val run=Attempt(params)
        current=run
        executor.execute {
            val source=object:GemmaTransfer.Network {
                override fun stopped()=run.stopped || paused(this@ModelJob)
                override fun open(url:java.net.URL):HttpsURLConnection {
                    if (stopped()) throw IOException("setup paused")
                    val net=run.network ?: throw IOException("network unavailable")
                    return (net.openConnection(url) as HttpsURLConnection).also { run.connection=it }
                }
            }
            val state=try {
                if (!source.stopped()) prefs(this).edit().remove("state").apply()
                GemmaTransfer(source,output(this),CoverDialogue.BYTES,CoverDialogue.SHA).install()
                ""
            } catch (_:GemmaTransfer.Invalid) { "invalid" }
              catch (_:GemmaTransfer.Full) { "space" }
              catch (_:Exception) { "retry" }
            run.connection=null
            handler.post {
                if (current===run && !run.stopped) {
                    current=null
                    if (!paused(this)) prefs(this).edit().putString("state",state).apply()
                    jobFinished(params,state.isNotEmpty() && !paused(this))
                }
            }
        }
        return true
    }
    // Android 14+ may change the assigned network while this job is running.
    // New ranges use the new route. A failed range resumes at the saved byte.
    override fun onNetworkChanged(params:JobParameters) {
        current?.network=params.network
    }
    override fun onStopJob(params:JobParameters):Boolean {
        val run=current
        current=null
        run?.stopped=true
        run?.connection?.let { connection -> Thread { runCatching { connection.disconnect() } }.start() }
        return !paused(this) && !ready(this)
    }
}
