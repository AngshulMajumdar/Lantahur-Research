package dev.lantahur.lab

import android.Manifest
import android.app.*
import android.app.job.*
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Fetch sealed envelopes while a screen is open, or on a scheduled Android wakeup. */
object Delivery {
    private const val JOB=40402
    private const val CHANNEL="chat-previews"
    private val ui=Handler(Looper.getMainLooper())
    private val network=Executors.newFixedThreadPool(3)
    private val inference=Executors.newSingleThreadExecutor()
    private val busy=mutableSetOf<ContactId>()
    private val generating=mutableSetOf<ContactId>()
    private val visible=AtomicBoolean()
    private val listeners=mutableMapOf<Any,(ContactId)->Unit>()
    private val retry=mutableMapOf<ContactId,Long>()
    private var timer:Runnable?=null
    private fun changed(id:ContactId) {
        listeners.values.toList().forEach {it(id)}
    }
    // Work belongs to the application, never a screen. Only plans and accepted
    // covers are read by the worker. Commits and state transitions run on main.
    private val working=mutableSetOf<ContactId>()
    private val failures=mutableMapOf<ContactId,Int>()
    private val after=mutableMapOf<ContactId,Long>()
    fun prepare(app:PilotApp,id:ContactId) {
        if(id in working || SystemClock.elapsedRealtime()<(after[id] ?: 0L)) return
        val source=CoverDialogue(app,id)
        if(!source.hasModel() || !source.pending()) return
        working.add(id)
        val attempt=failures[id] ?: 0
        inference.execute {
            val line=runCatching { source.generate(attempt) }.getOrNull()
            ui.post {
                working.remove(id)
                if(line!=null && runCatching {source.commit(line)}.getOrDefault(false)) {
                    failures.remove(id)
                    after.remove(id)
                    changed(id)
                    prepare(app,id)
                } else {
                    failures[id]=attempt+1
                    val wait=if(attempt<2) 5000L else 60000L
                    after[id]=SystemClock.elapsedRealtime()+wait
                    ui.postDelayed({if(visible.get()) prepare(app,id)},wait)
                }
            }
        }
    }
    fun watch(activity:Activity,listener:(ContactId)->Unit) {
        val app=activity.application as? PilotApp ?: return
        listeners[activity]=listener
        visible.set(true)
        val scheduler=app.getSystemService(JobScheduler::class.java)
        runCatching {
            if(scheduler?.getPendingJob(JOB)==null) scheduler?.schedule(JobInfo.Builder(JOB,
                ComponentName(app,DeliveryJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true).setPeriodic(15*60*1000L).build())
        }
        timer?.let {ui.removeCallbacks(it)}
        timer=object:Runnable {
            override fun run() {
                if(listeners.isEmpty()) return
                sweep(app,{visible.get()}) {}
                ui.postDelayed(this,5000)
            }
        }.also {ui.post(it)}
    }
    fun leave(activity:Activity) {
        listeners.remove(activity)
        visible.set(listeners.isNotEmpty())
        if(listeners.isEmpty()) timer?.let {ui.removeCallbacks(it)}
    }
    fun clear(app:Context,id:ContactId) {
        app.getSystemService(NotificationManager::class.java)?.cancel(id.toString(),1)
    }
    private fun notify(app:PilotApp,item:Contact,text:String) {
        if(Build.VERSION.SDK_INT>=33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return
        val manager=app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL,"Chat previews",NotificationManager.IMPORTANCE_DEFAULT))
        val target=Intent(app,ChatsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val tap=PendingIntent.getActivity(app,0,target,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n=Notification.Builder(app,CHANNEL).setSmallIcon(R.drawable.ic_message)
            .setContentTitle(item.alias).setContentText(text).setContentIntent(tap)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true).build()
        manager.notify(item.id.toString(),1,n)
    }
    fun sweep(app:PilotApp,active:()->Boolean,finish:()->Unit) {
        val items=runCatching {app.contacts.all()}.getOrDefault(emptyList())
        if(items.isEmpty()) {finish();return}
        var remaining=items.size
        fun done(){ if(--remaining==0) finish() }
        for(item in items) {
            val id=item.id
            if(visible.get()) prepare(app,id)
            val spool=app.mailbox(id)
            app.composerFor(id).pump()
            if(!spool.unattended() || !busy.add(id)) {done();continue}
            network.execute {
                val count=runCatching {spool.collect(12,{active()})}.getOrDefault(0)
                ui.post {
                    busy.remove(id)
                    if(count>0) changed(id)
                    val ids=runCatching {spool.previewIds()}.getOrDefault(emptyList())
                    val cover=CoverDialogue(app,id)
                    if(!active() || !spool.unattended() || ids.isEmpty() || !cover.hasModel() ||
                        SystemClock.elapsedRealtime()<(retry[id] ?: 0L) || !generating.add(id)) {
                        done()
                    } else {
                        inference.execute {
                            val line=runCatching { if(active() && spool.unattended()) cover.incoming(ids) else null }.getOrNull()
                            ui.post {
                                generating.remove(id)
                                if(line!=null && active() && spool.unattended() &&
                                   runCatching { cover.stage(line,spool.previewIds()) }.getOrDefault(false)) {
                                    changed(id)
                                    runCatching {notify(app,item,line.text)}
                                } else if(line==null) retry[id]=SystemClock.elapsedRealtime()+10000
                                done()
                            }
                        }
                    }
                }
            }
        }
    }
}

class DeliveryJob: JobService() {
    private var active=AtomicBoolean()
    override fun onStartJob(params:JobParameters):Boolean {
        val running=AtomicBoolean(true)
        active=running
        Delivery.sweep(application as PilotApp,running::get) {
            if(running.getAndSet(false)) jobFinished(params,false)
        }
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean {active.set(false);return true}
}
