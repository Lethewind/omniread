package dev.lethewind.omniread.panels

import dev.lethewind.omniread.Panels
import dev.lethewind.omniread.Pin
import java.io.File

internal const val MAX_PINS = 4

internal data class RailSlot(val left: Boolean, val rank: Int) {
    // Allocate from opposite ends so either side can use all four windows.
    val windowIndex: Int get() = if (left) rank else MAX_PINS - 1 - rank
}

internal class PinContent(
    val directory: File,
    val pin: Pin,
    val jump: (Pin) -> Unit,
    val dismiss: (Pin) -> Unit,
    val select: (Pin) -> Unit,
)

internal class PanelSet(private val render: (Map<RailSlot, PinContent>) -> Unit) : Panels {
    private var visible = emptyList<PinContent>()
    private var closed = false

    override fun show(
        directory: File,
        pins: List<Pin>,
        jump: (Pin) -> Unit,
        dismiss: (Pin) -> Unit,
        select: (Pin) -> Unit,
    ) {
        if (closed) return
        val remove: (Pin) -> Unit = { pin ->
            // The reader may synchronously supply a new snapshot from dismiss.
            visible = visible.filterNot { it.pin.id == pin.id }
            display()
            dismiss(pin)
        }
        visible = pins.asSequence().distinctBy { it.id }.take(MAX_PINS)
            .map { PinContent(directory, it, jump, remove, select) }
            .toList()
        display()
    }

    private fun display() {
        var left = 0
        var right = 0
        render(visible.associateBy {
            val side = it.pin.leftSide
            RailSlot(side, if (side) left++ else right++)
        })
    }

    override fun close() {
        if (closed) return
        closed = true
        visible = emptyList()
        render(emptyMap())
    }
}
