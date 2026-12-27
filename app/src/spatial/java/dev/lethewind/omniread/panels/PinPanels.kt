package dev.lethewind.omniread.panels

import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.os.bundleOf
import com.pico.spatial.core.platform.SpatialBuild
import com.pico.spatial.ui.foundation.dsl.Form
import com.pico.spatial.ui.foundation.dsl.Placement
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.platform.containers.closeWindowContainer
import com.pico.spatial.ui.platform.containers.openWindowContainer
import dev.lethewind.omniread.Panels

class PinPanels(overlay: FrameLayout) : Panels by createPanels(overlay)

private const val MAIN_WINDOW = "omniread.main"
private const val WINDOW_TAG = "omniread.pin.tag"
private const val WIDTH = 384
private const val GAP = 24
private val windows = List(MAX_PINS) { index ->
    PinWindow(
        id = "omniread.pin.$index",
        launch = { context, id, tag -> context.openWindowContainer(id, tag, bundleOf(WINDOW_TAG to tag)) },
        dismiss = { context, id, tag -> context.closeWindowContainer(id, tag) },
    )
}
private var registered = false

private fun createPanels(overlay: FrameLayout): Panels {
    if (!registered) return PanelSet(FloatingPanels(overlay)::render)
    return PanelSet(WindowPanels(overlay, windows)::render)
}

/** Register alongside the main container in Application.launch. */
fun SpatialAppScope.registerPinWindows() {
    if (registered) return
    registered = tryWindowOperation {
        if (!SpatialBuild.isSpatialPlatform()) return
        for (window in windows) {
            WindowContainer(
                id = window.id,
                form = Form.Planar,
                defaultSize = WindowContainerSize(WIDTH.dp, 352.dp),
                enableMaterialBackground = false,
                placement = {
                    val main = containers.firstOrNull { it.id == MAIN_WINDOW }
                    val slot = window.current?.slot
                    if (main == null || slot == null) {
                        Placement.none()
                    } else {
                        val gap = (GAP + slot.rank * (WIDTH + GAP)).dp
                        if (slot.left) Placement.left(main, gap) else Placement.right(main, gap)
                    }
                },
            ) {
                val tag = bundle?.getString(WINDOW_TAG)
                AndroidView(
                    factory = { context -> PinCard(context).also { window.attach(tag, it) } },
                    modifier = Modifier.fillMaxSize(),
                    onReset = null,
                    onRelease = window::release,
                )
            }
        }
    }
}
