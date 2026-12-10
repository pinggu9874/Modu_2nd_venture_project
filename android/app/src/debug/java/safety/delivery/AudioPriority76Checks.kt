package safety.delivery

object AudioPriority76Checks {
    @JvmStatic fun main(args:Array<String>){
        var checks=0
        fun expect(condition:Boolean){check(condition);checks++}
        val p=AudioPriority76()
        expect(!p.defer(0,0));expect(!p.defer(31,1999))
        expect(p.defer(32,0));expect(p.defer(17,0));expect(!p.defer(16,1499))
        expect(p.defer(1,2000));expect(p.defer(1,1500));expect(!p.defer(1,1499))
        expect(p.defer(10000,0));expect(!p.defer(0,60000))
        expect(runCatching{p.defer(-1,0)}.isFailure)
        expect(p.probeAllowed(0,32768));expect(!p.probeAllowed(1999,31));expect(p.probeAllowed(2000,31))
        expect(!p.probeAllowed(1000,31));expect(p.probeAllowed(4000,31))
        val head=AudioPriority76()
        expect(!head.probeAllowed(0,34846));expect(!head.probeAllowed(1999,34846));expect(head.probeAllowed(2000,34846))
        expect(!head.probeAllowed(2000,31));expect(head.probeAllowed(4000,32768))
        val maximum=AudioPriority76()
        expect(!maximum.probeAllowed(0,524288));expect(!maximum.probeAllowed(29999,524288));expect(maximum.probeAllowed(30000,524288))
        expect(!maximum.probeAllowed(31999,1));expect(maximum.probeAllowed(32000,32768))
        expect(runCatching{maximum.probeAllowed(34000,524289)}.isFailure)
        val hugeClock=AudioPriority76()
        expect(hugeClock.probeAllowed(0,32768));expect(hugeClock.probeAllowed(Long.MAX_VALUE,524288))
        expect(!hugeClock.probeAllowed(Long.MAX_VALUE-1,1))
        val reset=AudioPriority76()
        expect(reset.defer(32,0));expect(!reset.probeAllowed(0,34846));expect(!reset.defer(0,0))
        expect(reset.defer(32,0));expect(!reset.probeAllowed(100000,34846));expect(reset.probeAllowed(102000,34846))
        println("AudioPriority76 Q009: $checks boundary checks passed")
    }
}
