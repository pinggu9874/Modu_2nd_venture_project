package safety.delivery

internal object PhoneProfile {
    const val MIB=1048576L
    val sizes=setOf(256,512,1536,3072)
    fun limit(mib:Int):Long{require(mib in sizes);return mib.toLong()*MIB}
    fun label(mib:Int)=when(mib){1536->"1.5GiB";3072->"3GiB";else->"${mib}MiB"}
    fun required(mib:Int)=limit(mib)+1024L*MIB
    fun warning(mib:Int)=(limit(mib)*4+4)/5
    fun canStart(mib:Int,available:Long)=available>=required(mib)
    fun level(mib:Int,used:Long)=when{used>=limit(mib)->"BLOCKED";used>=warning(mib)->"WARNING";else->"NORMAL"}
    fun minutesLeft(limit:Long,used:Long,bytesPerSecond:Double):Long?{
        if(used>=limit)return 0
        if(bytesPerSecond<=0 || !bytesPerSecond.isFinite())return null
        return ((limit-used)/bytesPerSecond/60.0).toLong()
    }
}
