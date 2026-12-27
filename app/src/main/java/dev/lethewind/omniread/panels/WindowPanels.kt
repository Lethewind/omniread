package dev.lethewind.omniread.panels

import android.content.Context
import android.widget.FrameLayout

/** Owns a reader's bindings to independently launched windows. All view changes run on main. */
internal class WindowPanels(private val overlay: FrameLayout, private val windows: List<PinWindow>) {
    private var fallback: FloatingPanels? = null
    private val owned get() = windows.filter { it.current?.owner === this }

    fun render(items: Map<RailSlot, PinContent>) {
        fallback?.let { return it.render(items) }
        for (window in owned) {
            if (window.current?.slot !in items) window.close()
        }
        for ((slot, item) in items) {
            val window = windows[slot.windowIndex]
            if (!window.show(this, slot, item)) return useOverlay(items)
        }
    }

    // A launch request can succeed without the system ever creating the child view.
    private fun onTimeout(pending: Binding) {
        val live = owned.mapNotNull { it.current }
        if (pending in live && pending.card == null) useOverlay(live.associate { it.slot to it.item })
    }

    private fun useOverlay(items: Map<RailSlot, PinContent>) {
        owned.forEach { it.close() }
        fallback = FloatingPanels(overlay).also { it.render(items) }
    }

    class Binding(val owner: WindowPanels, val slot: RailSlot, val tag: String, var item: PinContent) {
        val context: Context get() = owner.overlay.context
        var card: PinCard? = null
        private val timeout = Runnable { owner.onTimeout(this) }

        fun awaitView() = owner.overlay.postDelayed(timeout, 5000L)
        fun cancelTimeout() = owner.overlay.removeCallbacks(timeout)
    }
}

internal class PinWindow(
    val id: String,
    private val launch: (Context, String, String) -> Unit,
    private val dismiss: (Context, String, String) -> Unit,
) {
    private var generation = 0L

    @Volatile
    var current: WindowPanels.Binding? = null
        private set

    fun show(owner: WindowPanels, slot: RailSlot, item: PinContent): Boolean {
        val live = current
        if (live != null && live.owner === owner && live.slot == slot) {
            live.item = item
            live.card?.bind(item)
            return true
        }
        close()
        val binding = WindowPanels.Binding(owner, slot, "pin-${++generation}", item)
        current = binding
        binding.awaitView()
        return tryWindowOperation { launch(binding.context, id, binding.tag) }
    }

    fun attach(tag: String?, card: PinCard) {
        val live = current
        if (live == null || live.tag != tag) {
            // A late launch must not attach to a slot already reused by another reader.
            if (tag != null) tryWindowOperation { dismiss(card.context, id, tag) }
            return
        }
        live.cancelTimeout()
        live.card?.release()
        live.card = card
        card.bind(live.item)
    }

    fun release(card: PinCard) {
        val live = current
        if (live?.card === card) {
            // Compose can recreate a view while its window is still alive. Preserve the tag
            // for a replacement, then restore the controls on the canvas if it never returns.
            live.card = null
            live.awaitView()
        }
        card.release()
    }

    fun close() {
        val live = current ?: return
        current = null
        live.cancelTimeout()
        live.card?.release()
        tryWindowOperation { dismiss(live.context, id, live.tag) }
    }
}

internal inline fun tryWindowOperation(block: () -> Unit): Boolean {
    return try {
        block()
        true
    } catch (_: RuntimeException) {
        false
    } catch (_: LinkageError) {
        false
    }
}
