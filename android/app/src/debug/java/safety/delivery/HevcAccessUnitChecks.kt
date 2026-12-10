package safety.media

object HevcAccessUnitChecks {
    @JvmStatic fun main(args:Array<String>) {
        var checks=0
        fun verify(ok:Boolean){check(ok);checks++}
        fun nal(type:Int,four:Boolean=false)= (if(four)byteArrayOf(0,0,0,1) else byteArrayOf(0,0,1))+byteArrayOf((type shl 1).toByte(),1,0x55,0x66)
        val config=nal(32)+nal(33,true)+nal(34)
        val mixed=config+nal(19,true)+nal(1)
        val planner=HevcAccessUnit()
        val first=planner.plan(mixed,1234)
        verify(first.size==1);verify(first.single().bytes.contentEquals(mixed));verify(!first.single().config&&first.single().key);verify(first.single().pts==1234L)
        verify(HevcAccessUnit.parse(first.single().bytes).count{it.type in 0..31}==2)
        val subsequent=planner.plan(nal(1)+nal(1,true),2345)
        verify(subsequent.size==1);verify(HevcAccessUnit.parse(subsequent.single().bytes).size==2);verify(!subsequent.single().key)
        val key=planner.plan(nal(21),3456)
        verify(key.size==2);verify(key[0].config);verify(HevcAccessUnit.parse(key[0].bytes).none{it.type in 0..31});verify(key[1].pts==3456L)
        planner.clear();verify(planner.plan(nal(19),1).size==1)
        for(type in listOf(32,33,34))verify(planner.plan(nal(type),0).all{it.config})
        verify(planner.plan(nal(19),2).size==2)
        verify(planner.plan(nal(35)+nal(39),0).isEmpty())
        val immutable=nal(1);val kept=planner.plan(immutable,4).single();immutable.fill(0);verify(kept.bytes.any{it!=0.toByte()})
        for(bad in listOf(byteArrayOf(),byteArrayOf(1,2,3),byteArrayOf(0,0,1),byteArrayOf(0,0,0,1,2),byteArrayOf(0,0,1,0x80.toByte(),1),byteArrayOf(0,0,1,2,0),nal(32)+byteArrayOf(0,0,1),ByteArray(HevcAccessUnit.MAX_PACKET+1))){
            verify(runCatching{planner.plan(bad,0)}.isFailure)
        }
        // Invalid mixed packet must not poison the previous complete config cache.
        val before=planner.plan(nal(19),5).first().bytes
        runCatching{planner.plan(nal(32,true)+byteArrayOf(0,0,1),0)}
        verify(planner.plan(nal(19),6).first().bytes.contentEquals(before))
        for(prefix in listOf(false,true))for(count in 1..30){
            val packet=(0 until count).fold(byteArrayOf()){a,i->a+nal(if(i==0)19 else 1,prefix)}
            val result=HevcAccessUnit().plan(packet,7);verify(result.size==1&&result.single().bytes.contentEquals(packet))
        }
        println("HEVC access unit checks: $checks passed")
    }
}
