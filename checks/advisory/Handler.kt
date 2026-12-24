package android.os
import java.util.concurrent.*
class Looper { companion object { fun getMainLooper()=Looper() } }
class Handler(@Suppress("UNUSED_PARAMETER") loop:Looper) {
    private val tasks=ConcurrentHashMap<Runnable,ScheduledFuture<*>>()
    private val timer=Executors.newSingleThreadScheduledExecutor()
    fun post(r:Runnable) { events.put(r) }
    fun removeCallbacks(r:Runnable) { tasks.remove(r)?.cancel(false); events.remove(r) }
    fun postDelayed(r:Runnable,ms:Long) {
        tasks[r]=timer.schedule({ events.put(r) },minOf(ms,100L),TimeUnit.MILLISECONDS)
    }
    companion object { val events=LinkedBlockingQueue<Runnable>() }
}
