package safety.delivery

object OutputRoute76Checks {
    @JvmStatic fun main(args:Array<String>) {
        val a=OutputRoute76.Candidate(1,"Ray-Ban Meta",OutputRoute76.Profile.A2DP)
        val b=a.copy(id=2,profile=OutputRoute76.Profile.BLE)
        val s=a.copy(id=3,profile=OutputRoute76.Profile.SCO)
        check(OutputRoute76.choose(listOf(a,b),0).id==1)
        check(OutputRoute76.choose(listOf(a,b),2).id==2)
        check(OutputRoute76.choose(listOf(a,b),999).id==1)
        check(OutputRoute76.choose(listOf(b),0).id==2)
        check(OutputRoute76.choose(listOf(a,a.copy(id=4),b),0).id==null)
        check(OutputRoute76.choose(listOf(a,b.copy(name="Ray-Ban Other")),0).id==null)
        check(OutputRoute76.choose(listOf(a.copy(name="Unknown headset")),0).id==null)
        check(OutputRoute76.choose(listOf(a,b,s),0,true).id==3)
        check(OutputRoute76.choose(listOf(a),0,true).id==null)
        check(OutputRoute76.choose(listOf(a,a),0).id==1)
        println("10 output preference boundaries passed; no physical routing or hearing claimed")
    }
}
