package safety.delivery

internal class VideoRelayProbe {
    private var writes=0L
    private var fast=0L
    private var high=0
    private var checkNs=0L
    private var diskNs=0L
    private var worstCheck=0L
    private var worstDisk=0L
    @Synchronized fun depth(n:Int){high=maxOf(high,n)}
    @Synchronized fun write(check:Long,disk:Long,quick:Boolean){
        writes++;if(quick)fast++
        checkNs+=check;diskNs+=disk
        worstCheck=maxOf(check,worstCheck);worstDisk=maxOf(disk,worstDisk)
    }
    @Synchronized fun summary()="queue_high=$high writes=$writes fast=$fast check_us="+checkNs/1000+
        " disk_us="+diskNs/1000+" max_check_us="+worstCheck/1000+" max_disk_us="+worstDisk/1000
}
