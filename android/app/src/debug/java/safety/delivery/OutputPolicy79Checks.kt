package safety.delivery
object OutputPolicy79Checks {
 @JvmStatic fun main(args:Array<String>){
  val a=OutputPolicy79.Device(1,"RB Meta A1b2",8)
  check(OutputPolicy79.choose(listOf(a),true,false).id==1)
  check(OutputPolicy79.choose(listOf(a.copy(name="rb meta a1B2")),true,false).id==1)
  for(name in listOf("My RB Meta A1b2","RB Meta A1b2 extra","RB Meta ZZZZ","RBMeta A1b2"))check(OutputPolicy79.choose(listOf(a.copy(name=name)),true,false).id==null)
  check(OutputPolicy79.choose(emptyList(),true,false).needsSelection)
  check(OutputPolicy79.choose(listOf(a,a.copy(id=2,name="RB Meta c3d4")),true,false).needsSelection)
  check(OutputPolicy79.choose(listOf(a),false,false).id==null)
  check(OutputPolicy79.choose(listOf(a.copy(type=2)),true,false).id==null)
  check(OutputPolicy79.choose(listOf(a.copy(type=7)),true,true).id==1)
  check(OutputPolicy79.choose(listOf(a.copy(type=7)),true,false).id==null)
  check(OutputPolicy79.choose(listOf(a.copy(id=17)),true,false,OutputPolicy79.nameHash(a.name)).id==17)
  check(OutputPolicy79.choose(listOf(a,a.copy(id=18)),true,false,OutputPolicy79.nameHash(a.name)).id==null)
  check(OutputPolicy79.choose(listOf(a),true,false,"old-selection").needsSelection)
  check(OutputPolicy79.choose(listOf(a,a.copy(id=18)),true,false,OutputPolicy79.nameHash(a.name),18).id==18)
  check(OutputPolicy79.choose(listOf(a,a.copy(id=18)),true,false,OutputPolicy79.nameHash(a.name),19).needsSelection)
  println("17 output policy checks passed; no actual Bluetooth or hearing claim")
 }
}
