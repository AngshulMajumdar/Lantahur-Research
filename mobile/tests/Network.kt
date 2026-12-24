package android.net
import java.net.*
class Network(val kind:String,val metered:Boolean,val serve:(URL)->URLConnection){
    var requests=0
    fun openConnection(url:URL):URLConnection {requests++;return serve(url)}
}
class ConnectivityManager {
    var activeNetwork:Network?=null
    val isActiveNetworkMetered get()=activeNetwork?.metered==true
}
