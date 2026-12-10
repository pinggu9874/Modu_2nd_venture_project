package safety.capture

/** One session owns one device. Reconnection never automatically resumes capture.
 * Thread-safe because frame callbacks run outside Main. No device identifiers are persisted.
 */
class SessionLifecycle {
    data class Lease(val generation: Long, val device: String)
    private var serial = 0L
    private var owner: Lease? = null
    private var ending = false
    private var disposed = false

    @Synchronized fun begin(registered: Boolean, device: String?): Lease? {
        if (disposed || owner != null || !registered || device == null) return null
        return Lease(++serial, device).also { owner = it; ending = false }
    }
    @Synchronized fun accepts(lease: Lease?): Boolean =
        !disposed && !ending && lease != null && owner == lease

    /** Returns the current owner needing termination, including A -> B without a null gap. */
    @Synchronized fun lostDevice(device: String?): Lease? =
        owner?.takeIf { !disposed && !ending && it.device != device }

    @Synchronized fun requestEnd(lease: Lease?): Boolean {
        if (!accepts(lease)) return false
        ending = true // invalidate all callbacks BEFORE stop(), which may emit synchronously
        return true
    }
    @Synchronized fun finish(lease: Lease?, cleanupSucceeded: Boolean): Boolean {
        if (disposed || lease == null || owner != lease || !ending) return false
        if (cleanupSucceeded) { owner = null; ending = false }
        // Cleanup failure stays locked; do not start over shared resources.
        return cleanupSucceeded
    }
    @Synchronized fun dispose() { disposed = true; ending = true; owner = null }
}
