package android.os
object Looper {fun getMainLooper()=this}
class Handler(looper:Looper){fun post(task:()->Unit)=task()}
