package safety.delivery

/** Track what this banner has presented. A recurring feed may reorder the same open cases. */
class VisibleCases82 {
    private val shown=mutableSetOf<String>()
    private var current:String?=null
    private var since=0L
    fun select(ids:List<String>,now:Long):String?{
        if(ids.isEmpty()){shown.clear();current=null;return null}
        shown.retainAll(ids.toSet())
        val retained=current?.takeIf{it in ids}
        if(retained!=null && now-since in 0 until 750L)return retained
        val next=ids.firstOrNull{it !in shown}?:retained?:ids.first()
        if(next!=current){current=next;since=now}
        return next
    }
    fun displayed(id:String){if(id==current)shown.add(id)}
}
