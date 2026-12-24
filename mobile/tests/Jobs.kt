package android.app.job
import android.content.*
import android.net.Network
class JobInfo(val type:Int) {
    companion object { const val NETWORK_TYPE_ANY=1;const val BACKOFF_POLICY_EXPONENTIAL=1 }
    class Builder(id:Int, name:ComponentName) {
        private var type=0
        fun setRequiredNetworkType(t:Int)=apply{type=t}
        fun setRequiresStorageNotLow(b:Boolean)=this
        fun setBackoffCriteria(n:Long,p:Int)=this
        fun setPersisted(b:Boolean)=this
        fun build()=JobInfo(type)
    }
}
class JobScheduler {
    companion object{const val RESULT_SUCCESS=1}
    var job:JobInfo?=null
    fun getPendingJob(id:Int)=job
    fun schedule(info:JobInfo):Int {job=info;return RESULT_SUCCESS}
    fun cancel(id:Int){job=null}
}
class JobParameters(val network:Network?)
abstract class JobService:Context(){
    val finished=java.util.concurrent.LinkedBlockingQueue<Boolean>()
    abstract fun onStartJob(params:JobParameters):Boolean
    abstract fun onNetworkChanged(params:JobParameters)
    abstract fun onStopJob(params:JobParameters):Boolean
    fun jobFinished(p:JobParameters,retry:Boolean){finished.add(retry)}
}
