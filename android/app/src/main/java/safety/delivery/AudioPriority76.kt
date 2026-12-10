package safety.delivery

/** Q-009: retain every packet; bound probes to one per 2s and 32KiB of accrued credit per 2s. */
internal class AudioPriority76 {
    private var deferred=false
    private var lastProbe:Long?=null
    private var refillAt:Long?=null
    private var credit=32768L
    fun defer(count:Int,oldestAgeMs:Long):Boolean {
        require(count>=0 && oldestAgeMs>=0)
        deferred=if(deferred)count>16 || count>0 && oldestAgeMs>=1500
            else count>=32 || count>0 && oldestAgeMs>=2000
        if(!deferred){lastProbe=null;refillAt=null;credit=32768L}
        return deferred
    }
    fun probeAllowed(now:Long,bytes:Long):Boolean {
        require(now>=0 && bytes in 0..524288L)
        val at=refillAt
        if(at==null)refillAt=now
        else {
            if(now<at)return false
            val periods=(now-at)/2000
            if(periods>0){
                // Cap before multiplication, including synthetic Long.MAX_VALUE clock tests.
                credit=minOf(524288L,credit+minOf(16L,periods)*32768L)
                refillAt=now-(now-at)%2000
            }
        }
        if(lastProbe?.let{now<it || now-it<2000}==true || bytes>credit)return false
        credit-=bytes;lastProbe=now;return true
    }
}
