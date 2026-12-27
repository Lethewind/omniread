package dev.lethewind.omniread.panels

import android.widget.FrameLayout
import dev.lethewind.omniread.Panels

class PinPanels(overlay: FrameLayout) : Panels by PanelSet(FloatingPanels(overlay)::render)
