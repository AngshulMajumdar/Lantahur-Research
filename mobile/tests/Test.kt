package dev.lantahur.lab
import android.app.job.*
import android.net.Network
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
class ChatActivity {class Provider}
object CoverDialogue {
    const val MODEL="test.bin"
    val BYTES=TransferTest.data.size.toLong()
    val SHA=java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(TransferTest.data))
}
fun main(){
    try {
        java.util.Random(91).nextBytes(TransferTest.data)
        for ((kind,metered) in listOf("SIM" to true,"Wi-Fi" to true,"Wi-Fi" to false)) {
            val job=ModelJob()
            val server=TransferTest.Server()
            val n=Network(kind,metered){server.open(it)}
            job.manager.activeNetwork=n
            ModelJob.schedule(job)
            check(job.scheduler.job?.type==JobInfo.NETWORK_TYPE_ANY)
            check(!ModelJob.describe(job).contains("Waiting"))
            ModelJob.pause(job,true)
            check(job.scheduler.job==null && !job.onStartJob(JobParameters(n)))
            ModelJob.pause(job,false)
            check(job.scheduler.job?.type==JobInfo.NETWORK_TYPE_ANY)
            check(job.onStartJob(JobParameters(n)))
            check(job.finished.poll(10,TimeUnit.SECONDS)==false && n.requests==1)
            check(File(job.noBackupFilesDir,CoverDialogue.MODEL).readBytes().contentEquals(TransferTest.data))
            check(!job.onStartJob(JobParameters(n)) && n.requests==1)
            job.noBackupFilesDir.deleteRecursively()
            println("PASS simulated $kind metered=$metered, schedule, pause, resume, verify, no repeat")
        }
        val job=ModelJob()
        check(ModelJob.describe(job).contains("Waiting for mobile data or Wi-Fi"))
        check(job.onStartJob(JobParameters(null)))
        check(job.finished.poll(10,TimeUnit.SECONDS)==true && !ModelJob.ready(job))
        val server=TransferTest.Server()
        val mobile=Network("SIM",true){server.open(it)}
        val wifi=Network("Wi-Fi",false){server.open(it)}
        server.broken=true
        check(job.onStartJob(JobParameters(wifi)))
        check(job.finished.poll(10,TimeUnit.SECONDS)==true && ModelJob.partial(job).length()==93331L)
        server.broken=false
        check(job.onStartJob(JobParameters(mobile)))
        check(job.finished.poll(10,TimeUnit.SECONDS)==false && server.offset==93331L && mobile.requests==1)
        check(ModelJob.ready(job))
        println("PASS simulated offline retry, interrupted Wi-Fi resumed over SIM at byte 93331")
        job.noBackupFilesDir.deleteRecursively()
        val change=ModelJob()
        val initial=TransferTest.Server()
        initial.code=302
        initial.redirect="https://us.aws.cdn.hf.co/file"
        val src=Network("SIM",true){change.onNetworkChanged(JobParameters(wifi));initial.open(it)}
        val before=wifi.requests
        check(change.onStartJob(JobParameters(src)))
        check(change.finished.poll(10,TimeUnit.SECONDS)==false && src.requests==1 && wifi.requests==before+1)
        check(ModelJob.ready(change))
        println("PASS simulated in-flight network change, next HTTPS request used new route")
        change.noBackupFilesDir.deleteRecursively()
        exitProcess(0)
    }catch(t:Throwable){t.printStackTrace();exitProcess(1)}
}
