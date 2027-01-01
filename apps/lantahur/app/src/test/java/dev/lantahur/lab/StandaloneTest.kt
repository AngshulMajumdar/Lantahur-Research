package dev.lantahur.lab

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.pm.ApplicationInfo
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], application=PilotApp::class)
class StandaloneTest {
    private val app get()=RuntimeEnvironment.getApplication() as PilotApp
    private fun labels(v:View):List<String> = when(v) {
        is TextView -> listOf(v.text.toString())
        is ViewGroup -> (0 until v.childCount).flatMap{labels(v.getChildAt(it))}
        else -> emptyList()
    }
    @Test fun newPackageStartsWithoutAnyPreviousInstallation() {
        assertEquals("dev.lantahur.janus.multi",app.packageName)
        if(System.getProperty("release.fixture")=="true") {
            assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)
            assertEquals("Lantahur", app.packageManager.getApplicationLabel(app.applicationInfo))
            assertEquals("Release", app.packageManager.getPackageInfo(app.packageName,0).versionName)
            assertNotNull(java.lang.invoke.MethodHandles.lookup().findVirtual(CoverDialogue::class.java,
                "request\$Lantahur_app_release",java.lang.invoke.MethodType.methodType(Pair::class.java)))
        }
        assertTrue(app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP == 0)
        assertTrue(app.contacts.all().isEmpty())
        assertFalse(ModelJob.ready(app))
        assertFalse(ModelJob.paused(app))
        assertNull(ThreadStore(app).header())
        assertFalse(CoverDialogue(app).pending())
        assertNull(CoverDialogue(app).preview())
        shadowOf(app).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")
        val screen=Robolectric.buildActivity(ChatsActivity::class.java).setup()
        val items=labels(screen.get().window.decorView)
        assertTrue("Start your first chat" in items)
        assertTrue("Create or join group" in items)
        assertTrue(items.any { "Add contact" in it })
        val jobs=app.getSystemService(JobScheduler::class.java)!!.allPendingJobs
        val job=jobs.single { it.service.className==ModelJob::class.java.name }
        assertEquals(app.packageName,job.service.packageName)
        assertEquals(JobInfo.NETWORK_TYPE_ANY,job.networkType)
        assertTrue(job.isPersisted)
        screen.pause().stop().destroy()
    }

    @Test fun newContactsAndGroupsHaveNoLegacyState() {
        assertTrue(app.contacts.all().isEmpty())
        val dm=app.contacts.add("Friend")
        val group=app.contacts.add("Club",true)
        assertNotEquals(dm.id,group.id)
        for(item in listOf(dm,group)) {
            assertNotEquals(ContactId.legacy,item.id)
            assertNull(ThreadStore(app,item.id).header())
            assertFalse(app.composerFor(item.id).available)
            assertTrue(app.mailbox(item.id).waiting().isEmpty())
            assertNull(CoverDialogue(app,item.id).listPreview(emptyList()))
        }
        assertEquals(listOf(dm,group),ContactBook(app).all())
    }

    @Test fun retainedModelSkipsSetupAcrossLaunchesAndSettings() {
        // Sparse size fixture only. No inference is attempted.
        val target=java.io.File(app.noBackupFilesDir,"gemma-e4b.litertlm")
        val scheduler=app.getSystemService(JobScheduler::class.java)!!
        assertFalse(target.exists())
        java.io.RandomAccessFile(target,"rw").use { it.setLength(3486040064L) }
        try {
            assertTrue(ModelJob.ready(app))
            assertTrue(CoverDialogue(app).hasModel())
            assertEquals("Ready on this phone",ModelJob.describe(app))
            shadowOf(app).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")
            app.getSharedPreferences("notifications",0).edit().putBoolean("asked",true).commit()
            repeat(3) {
                val list=Robolectric.buildActivity(ChatsActivity::class.java).setup()
                list.pause().stop().destroy()
                val setup=Robolectric.buildActivity(MainActivity::class.java).setup()
                assertTrue("Ready on this phone" in labels(setup.get().window.decorView))
                setup.pause().stop().destroy()
                assertFalse(scheduler.allPendingJobs.any { it.service.className==ModelJob::class.java.name })
                assertEquals(3486040064L,target.length())
            }
        } finally { target.delete() }
    }
    @Test fun failedDigestRemainsPausedAcrossNewScreen() {
        app.getSharedPreferences("local-engine-v1",0).edit().putString("state","invalid").commit()
        val scheduler=app.getSystemService(JobScheduler::class.java)!!
        repeat(2) {
            ModelJob.schedule(app)
            assertTrue(ModelJob.paused(app))
            assertFalse(scheduler.allPendingJobs.any{it.service.className==ModelJob::class.java.name})
        }
        ModelJob.pause(app,false)
        assertFalse(ModelJob.paused(app))
        assertTrue(scheduler.allPendingJobs.any{it.service.className==ModelJob::class.java.name})
    }
}
