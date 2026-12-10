package safety.delivery

/** Main-thread state for the preview the operator already started. Never stored across restart. */
class PreviewHold81 {
    data class Scope(val session: Any, val owner: Any, val route: Any, val capture: Long, val network: Long, val control: Long)
    private var scope: Scope? = null
    private var stoppedAt: Long? = null
    val pending get() = stoppedAt != null

    fun streaming(current: Scope?) { scope=current; stoppedAt=null }
    fun cancel() { scope=null; stoppedAt=null }
    fun hold(current: Scope?, now: Long, transient: Boolean): Boolean {
        if (!transient || current==null || current!=scope) { cancel(); return false }
        if (stoppedAt==null) stoppedAt=now
        return valid(current,now)
    }
    fun valid(current: Scope?, now: Long): Boolean {
        val since=stoppedAt ?: return false
        if (current!=null && current==scope && now-since in 0..15000L) return true
        cancel()
        return false
    }
    fun take(current: Scope?, now: Long, fullyAuthorized: Boolean): Boolean {
        if (!valid(current,now) || !fullyAuthorized) return false
        cancel()
        return true
    }
}
