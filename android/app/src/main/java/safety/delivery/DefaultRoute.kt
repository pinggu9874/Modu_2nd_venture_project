package safety.delivery

/** Android serializes callbacks for one registration. Ignore obsolete losses and duplicate announcements. */
internal class DefaultRoute<T>(initial: T?) {
    var selected: T? = initial
        private set

    fun transition(next: T?): Boolean {
        if (selected == next) return false
        selected = next
        return true
    }

    fun lost(network: T, current: T?): Boolean =
        network == selected && transition(current?.takeUnless { it == network })
}
