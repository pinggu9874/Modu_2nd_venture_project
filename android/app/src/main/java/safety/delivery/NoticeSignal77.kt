package safety.delivery

import java.util.concurrent.CopyOnWriteArraySet

/** A redraw hint only. Observers read the latest authorized snapshot; no captured event body. */
internal class NoticeSignal77 {
    private val observers = CopyOnWriteArraySet<() -> Unit>()
    fun add(observer: () -> Unit) { observers.add(observer) }
    fun remove(observer: () -> Unit) { observers.remove(observer) }
    fun changed() {
        // A failed view observer must not prevent durable alert handling or another observer.
        for (observer in observers) runCatching { observer() }
    }
}
