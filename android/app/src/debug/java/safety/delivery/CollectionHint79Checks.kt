package safety.delivery
object CollectionHint79Checks {
 @JvmStatic fun main(args:Array<String>){
  fun h(closed:Boolean=false,active:Boolean=true,http:Int=200,timeout:Boolean=false,contact:Boolean=true,field:Boolean=true)=CollectionHint79.resolve(closed,active,http,timeout,contact,field)
  check(h(closed=true,http=401,timeout=true).code=="closed")
  check(h(active=false).code=="inactive")
  check(h(http=401,contact=false).code=="authorization")
  check(h(http=403,timeout=true).code=="authorization")
  check(h(timeout=true,contact=false).code=="timeout")
  check(h(http=500,contact=false).code=="connection")
  check(h(http=0,contact=false).code=="connection")
  check(h(field=false).code=="field")
  check(h().code=="ready")
  check(!h(http=404,contact=false).message.contains("행사 종료"))
  println("10 admission message boundary checks passed")
 }
}
