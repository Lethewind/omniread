package dev.lethewind.omniread.comic

import android.content.Context
import android.content.res.ColorStateList
import android.transition.Fade
import android.transition.TransitionManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import dev.lethewind.omniread.Caption
import dev.lethewind.omniread.ComicPages
import dev.lethewind.omniread.Engine
import dev.lethewind.omniread.Glass
import dev.lethewind.omniread.Inference
import dev.lethewind.omniread.Ink
import dev.lethewind.omniread.R
import dev.lethewind.omniread.Ornament
import dev.lethewind.omniread.Reader
import dev.lethewind.omniread.ReaderSession
import dev.lethewind.omniread.divide
import dev.lethewind.omniread.dp
import dev.lethewind.omniread.editor
import dev.lethewind.omniread.glass
import dev.lethewind.omniread.append
import dev.lethewind.omniread.command
import dev.lethewind.omniread.label
import dev.lethewind.omniread.note
import dev.lethewind.omniread.tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ComicReader(
    context: Context,
    private val session: ReaderSession,
    pages: ComicPages,
) : Reader(context) {
    private val images = ComicImages(pages, session.book.sample) {
        context.assets.open("samples/comic.json").bufferedReader().use { it.readText() }
    }
    private val translator = ComicTranslator(BubbleCache(session.directory.resolve("bubbles")))
    private var options = session.progress.comic?.options ?: Options()
    private var position = Position(session.progress.page, session.progress.comic?.fraction ?: 0f)
    private var pendingTurns = 0
    private var pendingScroll = 0f
    private var repaint = false
    private var rendering: Job? = null
    private var warming: Job? = null
    /** The next frame shows another place, which must not wait for the refinement. */
    private var moving = true
    private var translating: Job? = null
    private var closed = false
    private val patches = session.progress.captions.associateTo(linkedMapOf()) {
        Bubble(it.page, it.region) to Speech(it.original, it.translation, it.manual)
    }
    private val hidden = mutableSetOf<Bubble>()
    private var showText = true
    private var vertical = false
    private var editing = false
    private var input: EditText? = null
    private val surface = ComicSurface(context, { redraw() }, ::tap, ::scroll, ::moveBox)
    private val ribbon = Ornament(context)
    private var arranging = false
    private val loading = ProgressBar(context)
    private val gauge = LeanGauge(context)
    private val tilt = HeadTurn(context, gauge::show) { turn(options.turnForSide(it)) }
    private val place = context.label("", 13, Ink.muted, bold = true).apply {
        gravity = Gravity.CENTER
        minWidth = context.dp(72)
    }
    private var chrome = true
    private val retire = Runnable { if (idle()) showChrome(false) else rest() }
    private var degrees = 0
    private var lifecycle: Lifecycle? = null
    private val observer = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) = updateSensor()
        override fun onPause(owner: LifecycleOwner) = tilt.stop()
    }

    init {
        // Keep the pre-IME volume key path active when a tap hides the toolbar.
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        clipChildren = false
        addView(surface, LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { bottomMargin = context.dp(BELOW) })
        addView(ribbon, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        loading.background = context.glass(22, Glass.smoke, 14)
        loading.setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
        loading.indeterminateTintList = ColorStateList.valueOf(Ink.accent)
        addView(loading, LayoutParams(context.dp(60), context.dp(60), Gravity.CENTER))
        addView(gauge, LayoutParams(context.dp(168), context.dp(32), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = context.dp(12)
        })
        controls()
    }

    private fun idle() = !editing && !arranging && input == null && surface.selection == null && surface.frame != null &&
        hasWindowFocus() && (isInTouchMode || !ribbon.hasFocus()) && !covered()

    // The host blocks focus below an open drawer.
    private fun covered() = generateSequence(parent) { it.parent }.filterIsInstance<ViewGroup>()
        .any { it.descendantFocusability == FOCUS_BLOCK_DESCENDANTS }

    /** Screen readers and directional focus need the controls to stay where they are. */
    private fun rest() {
        removeCallbacks(retire)
        val manager = context.getSystemService(AccessibilityManager::class.java)
        if (chrome && !closed && isAttachedToWindow && manager?.isTouchExplorationEnabled != true) postDelayed(retire, 6000L)
    }

    private fun showChrome(visible: Boolean) {
        if (chrome == visible) return
        chrome = visible
        if (isLaidOut) TransitionManager.beginDelayedTransition(this, Fade().addTarget(ribbon).setDuration(180))
        if (!visible) arrange(false)
        ribbon.visibility = if (visible) View.VISIBLE else View.GONE
        surface.layoutParams = (surface.layoutParams as LayoutParams).apply {
            bottomMargin = if (visible) context.dp(BELOW) else 0
        }
        session.toggleChrome()
        rest()
    }

    override fun onInterceptHoverEvent(event: MotionEvent): Boolean {
        if (event.y >= ribbon.top) rest()
        return super.onInterceptHoverEvent(event)
    }

    private fun arrange(open: Boolean) {
        if (arranging == open) return
        arranging = open
        controls()
    }

    private fun controls() {
        rest()
        ribbon.buildTray(if (arranging && !editing) ({ layoutTools() }) else null)
        ribbon.build { if (editing) editingTools() else readingTools() }
        val field = input ?: return
        field.requestFocus()
        field.post { context.getSystemService(InputMethodManager::class.java)?.showSoftInput(field, 0) }
    }

    private fun LinearLayout.readingTools() {
        // Each arrow sits on the side the page turns towards.
        val leftStep = if (options.mode == ReadingMode.STRIP) -1 else options.turnForSide(-1)
        fun title(step: Int) = if (step > 0) "下一页" else "上一页"
        tool(R.drawable.ic_back, title(leftStep)) { turn(leftStep) }
        (place.parent as? ViewGroup)?.removeView(place)
        append(place, 0)
        tool(R.drawable.ic_forward, title(-leftStep)) { turn(-leftStep) }
        divide()
        if (patches.isNotEmpty()) {
            val visible = showText && patches.keys.any { it !in hidden }
            tool(R.drawable.ic_eye, if (visible) "看原图" else "看译文") {
                showText = !visible
                if (showText) hidden.clear()
                controls()
                redraw()
            }
        }
        tool(MODE_ICONS[options.mode.ordinal], "版式", active = arranging) { arrange(!arranging) }
        command("译气泡", R.drawable.ic_translate, primary = true) { edit(true) }
    }

    /** Set once per book, then out of the way. */
    private fun LinearLayout.layoutTools() {
        for (mode in ReadingMode.entries) {
            command(mode.title, MODE_ICONS[mode.ordinal], active = mode == options.mode) {
                if (mode != options.mode) configure(options.copy(mode = mode))
            }
        }
        divide()
        if (options.mode != ReadingMode.STRIP) {
            command(if (options.rtl) "右起" else "左起", if (options.rtl) R.drawable.ic_to_left else R.drawable.ic_to_right) {
                configure(options.copy(rtl = !options.rtl))
            }
        }
        if (options.mode == ReadingMode.SPREAD) {
            command(if (options.cover) "封面单显" else "封面配对", R.drawable.ic_cover) {
                configure(options.copy(cover = !options.cover))
            }
        }
        command(if (degrees == 0) "偏头 关" else "偏头 ${degrees}°", R.drawable.ic_tilt, active = degrees != 0) {
            val steps = listOf(0, 15, 20, 25, 10)
            degrees = steps[(steps.indexOf(degrees) + 1) % steps.size]
            updateSensor()
            controls()
        }
        val spatial = session.spatialCore
        command(if (spatial) "精修 开" else "精修 关", R.drawable.ic_spark, active = spatial) { setSpatialCore(!spatial) }
    }

    private fun setSpatialCore(on: Boolean) {
        fun apply() {
            session.setSpatialCore(on)
            controls()
            redraw()
        }
        if (!on) return apply()
        // The first use loads the library, which does not belong on the main thread.
        session.scope.launch {
            val available = withContext(Dispatchers.IO) { SpatialCore.available }
            if (closed) return@launch
            if (available) apply() else session.message("本机无法使用气泡精修，继续使用原版处理")
        }
    }

    private fun LinearLayout.editingTools() {
        val selected = surface.selection
        val field = input
        if (field != null && selected != null) {
            addView(field, LinearLayout.LayoutParams(context.dp(260), WRAP_CONTENT).apply { marginEnd = context.dp(6) })
            command("查词") {
                val hit = JapaneseDictionary.lookup(field.text.toString())
                if (hit == null) session.message("本地词典未收录，可直接输入中文并贴上")
                else {
                    endInput()
                    put(selected, hit.copy(manual = true))
                }
            }
            command("取消") {
                endInput()
                controls()
            }
            command("贴上中文", primary = true) {
                val value = field.text.toString().trim()
                if (value.isNotEmpty()) {
                    endInput()
                    put(selected, Speech("", value, manual = true))
                }
            }
            return
        }
        if (selected == null) note("点选气泡，长按可手动框选") else {
            command(if (session.ai.engine == Engine.OFFLINE) "翻译" else "联网翻译", R.drawable.ic_translate) {
                translate(selected, preferSample = false)
            }
            command("输入文字", R.drawable.ic_keyboard) {
                cancelTranslation()
                input = context.editor("日文查词或输入中文", single = true).apply {
                    setText(patches[selected]?.ja.orEmpty())
                    selectAll()
                }
                controls()
            }
            if (selected in patches) {
                divide()
                command(if (showText && selected !in hidden) "看原图" else "看译文", R.drawable.ic_eye) { toggle(selected) }
                command(if (vertical) "竖排" else "横排", if (vertical) R.drawable.ic_vertical else R.drawable.ic_horizontal) {
                    vertical = !vertical
                    controls()
                    redraw()
                }
            }
            divide()
            note("拖框移动，拖角缩放")
        }
        command("完成", R.drawable.ic_check, primary = true) { edit(false) }
    }

    private fun endInput() {
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
        input = null
    }

    private fun edit(enable: Boolean) {
        if (input != null) endInput()
        cancelTranslation()
        editing = enable
        arranging = false
        surface.selection = null
        if (enable) showChrome(true)
        controls()
        updateSensor()
    }

    private fun configure(next: Options) {
        val keepOffset = options.mode == ReadingMode.STRIP && next.mode == ReadingMode.STRIP
        options = next
        controls()
        if (keepOffset) redraw() else goTo(position.page)
    }

    override fun goTo(page: Int) {
        if (closed) return
        if (editing) edit(false)
        rendering?.cancel()
        position = Position(page)
        moving = true
        pendingTurns = 0
        pendingScroll = 0f
        redraw()
    }

    private fun turn(step: Int) {
        if (closed || input != null) return
        if (editing) edit(false)
        pendingTurns += step
        moving = true
        redraw()
    }

    private fun scroll(pixels: Float) {
        if (options.mode != ReadingMode.STRIP || editing || closed) return
        pendingScroll += pixels
        moving = true
        redraw()
    }

    private fun redraw() {
        warming?.cancel()
        if (closed || surface.width <= 0 || surface.height <= 0) return
        // A resize or lettering change can coincide with a turn. Finish that relative move
        // before painting the updated state. Only an absolute jump supersedes it.
        if (rendering?.isActive == true) {
            repaint = true
            return
        }
        rendering = session.scope.launch {
            try {
                do {
                    repaint = false
                    val quick = moving
                    moving = false
                    val turns = pendingTurns
                    val scroll = pendingScroll
                    pendingTurns = 0
                    pendingScroll = 0f
                    val shown = if (showText) {
                        patches.filterKeys { it !in hidden }.map { Patch(it.key, it.value) }
                    } else emptyList()
                    val layout = options
                    val frame = images.frame(
                        position, layout, surface.width, surface.height, turns, scroll, shown, vertical,
                        session.spatialCore, quick,
                    )
                    position = frame.position
                    surface.frame = frame
                    val shownPages = frame.pages.map { it.slot.page + 1 }.sorted()
                    place.text = if (layout.mode == ReadingMode.SPREAD && shownPages.size == 2) {
                        "${shownPages.first()}–${shownPages.last()} / ${frame.total}"
                    } else "${position.page + 1} / ${frame.total}"
                    session.report(position.page, frame.total, ComicView(layout, position.fraction))
                    if (!repaint) warm(frame, layout, shown, vertical)
                } while (repaint)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                session.message("页面读取失败，请重试或跳至其他页")
            } finally {
                if (translating?.isActive != true) loading.visibility = View.GONE
            }
        }
    }

    /** Refines the page on screen if it was shown in a hurry, then paints the next one ahead. */
    private fun warm(frame: Frame, layout: Options, shown: List<Patch>, vertical: Boolean) {
        if (!session.spatialCore) return
        warming = session.scope.launch {
            delay(120)
            try {
                suspend fun paint(turns: Int) =
                    images.warm(frame.position, layout, frame.width, frame.height, turns, shown, vertical)
                if (frame.rough) {
                    paint(0)
                    // This cancels the current job. The refined frame continues with the next page.
                    redraw()
                } else paint(1)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The page on screen stays as it is, and a turn paints its page by itself.
            } catch (_: OutOfMemoryError) {
                // Painting ahead is optional.
            }
        }
    }

    private fun tap(x: Float, y: Float, longPress: Boolean) {
        if (closed || input != null) return
        if (arranging) return arrange(false)
        val frame = surface.frame ?: return
        val slot = frame.pages.firstOrNull { it.slot.hit(x, y) != null }?.slot
        if (slot != null) {
            val point = slot.normalized(x, y)
            fun Bubble.matches() = page == slot.page && box.contains(point)
            val saved = patches.keys.lastOrNull { it.matches() }
            val sample = frame.script.keys.firstOrNull { it.matches() }
            if (editing) cancelTranslation()
            if (longPress && !editing) edit(true)
            if (saved != null) {
                val selecting = editing && surface.selection != saved
                if (editing) surface.selection = saved
                if (selecting) surface.ripple(saved)
                // The first tap only picks a balloon up. A second one compares it with the original.
                if (longPress || selecting) controls() else toggle(saved)
                return
            }
            if (sample != null) {
                if (editing) surface.selection = sample
                put(sample, frame.script.getValue(sample))
                return
            }
            if (editing) {
                choose(slot.page, point, longPress)
                return
            }
        }
        if (editing) return
        val strip = options.mode == ReadingMode.STRIP
        val ratio = if (strip) y / surface.height else x / surface.width
        when {
            ratio < .32f -> turn(if (strip) -1 else options.turnForSide(-1))
            ratio > .68f -> turn(if (strip) 1 else options.turnForSide(1))
            else -> showChrome(!chrome)
        }
    }

    private fun choose(page: Int, point: Point, manual: Boolean) {
        surface.selection = null
        controls()
        val ai = session.ai
        translating = session.scope.launch {
            try {
                val detected = if (manual) null else images.detect(page, point, session.spatialCore)
                val bubble = Bubble(page, detected ?: BrightBubbles.manual(point))
                surface.selection = bubble
                controls()
                if (detected != null) requestText(bubble, true, ai)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                session.message("气泡读取失败，请重新框选")
            } finally {
                loading.visibility = View.GONE
            }
        }
    }

    private fun translate(bubble: Bubble, preferSample: Boolean) {
        cancelTranslation()
        val ai = session.ai
        translating = session.scope.launch {
            try {
                requestText(bubble, preferSample, ai)
            } finally {
                loading.visibility = View.GONE
            }
        }
    }

    private suspend fun requestText(bubble: Bubble, preferSample: Boolean, ai: Inference) {
        val sample = surface.frame?.script?.get(bubble)
        loading.visibility = View.VISIBLE
        val result = try {
            withContext(Dispatchers.IO) {
                translator.translate(ai, bubble, sample, preferSample) { images.crop(bubble) }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (bubble != surface.selection) return
        when {
            result != null -> put(bubble, result)
            ai.engine == Engine.OFFLINE -> session.message("离线词典未匹配，请在设置中配置视觉模型，或输入文字、体验示例漫画")
            else -> session.message("暂时无法翻译，请微调选框、输入文字或检查 AI 服务")
        }
    }

    private fun cancelTranslation() {
        translating?.cancel()
        translating = null
        loading.visibility = View.GONE
    }

    private fun moveBox(from: Bubble, to: Bubble) {
        cancelTranslation()
        val saved = patches.remove(from)
        if (hidden.remove(from)) hidden.add(to)
        if (saved != null) {
            patches[to] = saved.copy(manual = true)
            saveCaptions()
            redraw()
        }
        controls()
    }

    private fun saveCaptions() {
        session.updateCaptions(patches.map { (bubble, speech) ->
            Caption(bubble.page, bubble.box, speech.ja, speech.zh, speech.manual)
        })
    }

    private fun put(bubble: Bubble, speech: Speech) {
        patches.remove(bubble)
        patches[bubble] = if (speech.manual) speech else speech.copy(ja = speech.ja.take(1000), zh = speech.zh.take(1000))
        if (patches.values.count { !it.manual } > 160) {
            val first = patches.entries.first { !it.value.manual }.key
            patches.remove(first)
            hidden.remove(first)
        }
        saveCaptions()
        showText = true
        hidden.remove(bubble)
        surface.ripple(bubble)
        controls()
        redraw()
    }

    private fun toggle(bubble: Bubble) {
        if (showText && bubble !in hidden) hidden.add(bubble) else hidden.remove(bubble)
        showText = true
        surface.ripple(bubble)
        controls()
        redraw()
    }

    override fun handleKey(event: KeyEvent): Boolean {
        if (closed || input != null) return false
        val step = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> options.turnForSide(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> options.turnForSide(1)
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_VOLUME_DOWN -> 1
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_VOLUME_UP -> -1
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) turn(step)
        return true
    }

    override fun onBack(): Boolean {
        if (input != null) {
            endInput()
            controls()
        } else if (editing) edit(false) else if (arranging) arrange(false) else return false
        return true
    }

    private fun updateSensor() {
        val active = !closed && !editing && isAttachedToWindow && isShown && hasWindowFocus() &&
            windowVisibility == VISIBLE && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != false
        if (!tilt.listen(if (active) degrees else 0)) {
            degrees = 0
            session.message("当前设备无法使用偏头翻页")
            controls()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (closed) return
        lifecycle = findViewTreeLifecycleOwner()?.lifecycle
        lifecycle?.addObserver(observer)
        updateSensor()
        rest()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) updateSensor() else tilt.stop()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) updateSensor() else tilt.stop()
    }

    override fun onDetachedFromWindow() {
        lifecycle?.removeObserver(observer)
        lifecycle = null
        removeCallbacks(retire)
        tilt.stop()
        super.onDetachedFromWindow()
    }

    override fun close() {
        if (closed) return
        closed = true
        removeCallbacks(retire)
        lifecycle?.removeObserver(observer)
        tilt.stop()
        rendering?.cancel()
        warming?.cancel()
        cancelTranslation()
        surface.frame = null
        images.close()
    }

    private companion object {
        /** The bar overlaps the page a little, where the arc of a spread leaves its middle empty. */
        const val BELOW = 30
        val MODE_ICONS = listOf(R.drawable.ic_spread, R.drawable.ic_single, R.drawable.ic_strip)
    }
}
