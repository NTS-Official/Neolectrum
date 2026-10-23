package dev.birb.wgpu.gui

import dev.birb.wgpu.WGPUMC
import dev.birb.wgpu.gui.options.Option
import dev.birb.wgpu.gui.widgets.CustomButtonWidget
import dev.birb.wgpu.gui.widgets.IOptionWidget
import dev.birb.wgpu.gui.widgets.TabWidget
import dev.birb.wgpu.gui.widgets.TextWidget
import dev.birb.wgpu.gui.widgets.TooltipWidget
import dev.birb.wgpu.gui.widgets.Widget
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.util.Mth
import kotlin.math.floor

/**
 * The video options screen: a title, one tab per page, the rows of the page being shown, and the
 * Apply / Undo buttons.
 *
 * It is a real [Screen] rather than a replacement for the game's own video settings screen, and it is
 * reached by replacing the button that opens that screen - see `OptionsScreenMixin`. That is what
 * keeps the game's own screen intact for anything that opens it directly, and what lets this one stay
 * a page of its own while Minecraft's half of the screen is still editable through it.
 *
 * The rendering API is the one place this file differs from 26.1 beyond a rename. 26.1 split
 * `Screen#render` into `extractRenderState` and moved the background call into the *final* wrapper
 * around it, so the 26.1 version deliberately draws no background. 1.21.1 is the other way round:
 * `Screen#renderWithTooltip` is the final wrapper and it only calls `render`, while `Screen#render`
 * itself is what calls `renderBackground` - so an override that skips its super would show the world
 * with no backdrop at all. `super.render` is therefore called first, once, which draws the blurred
 * backdrop exactly as often as vanilla does.
 */
class OptionPageScreen(private val parent: Screen) :
    Screen(Component.translatable("wgpu_mc.screen.video_options")) {

    companion object {
        /**
         * The share of the monitor's width the list of settings may use.
         *
         * The page is laid out from the *display* rather than from the window, so that it is the
         * same size in a maximised window, a half-screen one and one that was just resized - the
         * rows stop being a different width every time the window's edge is dragged. A window on a
         * smaller display gets a smaller page, which is what makes the widest rows fit there.
         */
        private const val WIDTH_SHARE_OF_MONITOR = 0.809

        /**
         * The limit when there is no monitor to measure: the width this page was fixed at before it
         * followed the display.
         */
        private const val FALLBACK_MAX_WIDTH = 2071

        /** How far one wheel notch scrolls the list of settings, in GUI units. */
        private const val SCROLL_STEP = 12
    }

    /**
     * The widest the list may be, in *pixels* - the monitor's width times
     * [WIDTH_SHARE_OF_MONITOR], rounded down. [getOptimalWidth] turns it into GUI units.
     */
    private var maxWidth = FALLBACK_MAX_WIDTH

    /** Where the window was when [maxWidth] was resolved, so a move to another display is noticed. */
    private var maxWidthAtX = Int.MIN_VALUE
    private var maxWidthAtY = Int.MIN_VALUE

    /** Whether the missing-monitor warning has been logged, which is once per screen. */
    private var warnedAboutMissingMonitor = false

    private val pages = OptionPages()
    var currentPage: OptionPages.Page = pages.getDefault()

    private val widgets: MutableList<Widget> = ArrayList()
    private val optionWidgets: MutableList<Widget> = ArrayList()
    private val previousOptionWidgets: MutableList<Widget> = ArrayList()

    private lateinit var tooltipWidget: TooltipWidget
    private var draggingWidget: Widget? = null
    private var hoveredOption: Option<*>? = null

    private var animation = 1.0

    /**
     * When this screen last drew, in [System.nanoTime] terms.
     *
     * The animation clock is real time rather than the tick's partial time - see the use in `render`,
     * where a frame-rate-dependent clock made the tooltip take seconds to appear.
     */
    private var lastRenderNanos = 0L
    private var previousWidth = 0
    private var previousHeight = 0
    private var buttonRowY = 0

    /** How far down the list of settings is scrolled, in GUI units. */
    private var scroll = 0

    /** How far it *can* be scrolled: zero while every row fits between the title and the buttons. */
    private var maxScroll = 0

    fun switchPage(page: OptionPages.Page) {
        if (currentPage == page) return

        currentPage = page
        previousOptionWidgets.clear()
        previousOptionWidgets.addAll(optionWidgets)
        animation = 0.0
        scroll = 0
        init()
    }

    override fun init() {
        optionWidgets.clear()

        if (width != previousWidth || height != previousHeight) {
            widgets.clear()
            initOtherThanOptions()
        }

        val x = 8 + TabWidget.WIDTH + 8
        val top = 8 + TextWidget.HEIGHT + 8
        val optimalWidth = getOptimalWidth()

        // The list lives between the title and the button row, and a page can be taller than that:
        // the debug section on the Electrum page is what pushed it past the bottom, where the last
        // row used to end up underneath Apply with no way to reach it. Rows outside the viewport
        // are left out of the render rather than clipped, which is why a row is only drawn when it
        // fits whole.
        val bottom = buttonRowY - 4
        val contentHeight = layoutHeight(top)

        // The tooltip is confined to the same band the rows live in: it explains a row, so it must
        // not be the thing that covers the Apply button or runs off the bottom of the window.
        tooltipWidget.confineTo(alignX(x), top, alignX(optimalWidth - 8), bottom)

        maxScroll = maxOf(0, contentHeight - bottom)
        scroll = scroll.coerceIn(0, maxScroll)

        var y = top - scroll
        for (group in currentPage) {
            for (entry in group) {
                if (y >= top && y + Widget.DEFAULT_HEIGHT <= bottom) {
                    val widget = entry.createWidget(alignX(x), y, optimalWidth - x - 8)

                    // A heading is laid out like an option and fades in with the page like one, but
                    // it is not an option: the hover and tooltip pass only ever sees the real ones.
                    if (entry is OptionPages.Entry.Setting) {
                        add(widget)
                    } else {
                        optionWidgets.add(widget)
                    }
                }

                y += Widget.DEFAULT_HEIGHT
            }
            y += 4
        }

        previousWidth = width
        previousHeight = height
    }

    /** Where the last row of the current page ends, laid out from [top] with nothing scrolled. */
    private fun layoutHeight(top: Int): Int {
        var y = top

        for (group in currentPage) {
            y += group.size * Widget.DEFAULT_HEIGHT + 4
        }

        return y
    }

    /**
     * Scrolls the list of settings, which only moves on a page tall enough to need it.
     *
     * The wheel is the only way to reach the settings below the fold, so a page that fits swallows
     * the event rather than passing it on - there is nothing underneath to scroll.
     */
    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (maxScroll <= 0) {
            return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
        }

        val next = (scroll - (scrollY * SCROLL_STEP).toInt()).coerceIn(0, maxScroll)
        if (next == scroll) {
            return true
        }

        scroll = next
        init()
        return true
    }

    private fun initOtherThanOptions() {
        val optimalWidth = getOptimalWidth()

        var x = 8
        var y = 8

        y += add(TextWidget(alignX(x), y, optimalWidth - 16, Component.translatable("wgpu_mc.screen.video_options"))).height + 8

        for (page in pages) {
            y += add(TabWidget(alignX(x), y, page) { page == currentPage }).height
        }

        tooltipWidget = add(TooltipWidget { hoveredOption })

        x = optimalWidth - 8
        y = height - 8 - Widget.DEFAULT_HEIGHT
        val buttonWidth = 100
        buttonRowY = y

        add(CustomButtonWidget(
            alignX(x - buttonWidth),
            y,
            { if (pages.isChanged()) Component.translatable("wgpu_mc.button.apply")
                else Component.translatable("wgpu_mc.button.close") },
            buttonWidth,
            { true },
            {
                if (pages.isChanged()) {
                    pages.apply()
                    saveVanillaOptions()
                } else {
                    onClose()
                }
            }
        ))

        add(CustomButtonWidget(
            alignX(x - buttonWidth - 4 - buttonWidth),
            y,
            { Component.translatable("wgpu_mc.button.undo") },
            buttonWidth,
            { pages.isChanged() },
            { pages.undo() }
        ))
    }

    private fun getOptimalWidth(): Int {
        // 1.21.1's `Window#getGuiScale` answers a `double` (26.1's answers the same units as an int),
        // so the division has to say where it rounds: truncating is the same as flooring here,
        // because both sides are positive.
        val guiScale = Minecraft.getInstance().window.guiScale
        return (monitorWidthLimit() / guiScale).toInt().coerceAtMost(width)
    }

    /**
     * The widest the list may be in pixels, from the monitor the window is on.
     *
     * The window's position is the cheap half of "which display is this on": `findBestMonitor` walks
     * GLFW's monitor list and compares rectangles, and this is called from [alignX], which every
     * widget of the page goes through. A window only changes monitor by moving - a fullscreen
     * toggle moves it too - so the position is what says the answer has gone stale.
     */
    private fun monitorWidthLimit(): Int {
        val window = Minecraft.getInstance().window
        if (window.x == maxWidthAtX && window.y == maxWidthAtY) {
            return maxWidth
        }

        maxWidthAtX = window.x
        maxWidthAtY = window.y

        val monitor = window.findBestMonitor()
        if (monitor == null) {
            // GLFW had no monitor to name. The page keeps the width it had rather than shrinking to
            // something unusable, and says so once instead of once per widget.
            if (!warnedAboutMissingMonitor) {
                warnedAboutMissingMonitor = true
                WGPUMC.LOGGER.warn(
                    "wgpu: no monitor was found for the window; the video options page keeps its {} pixel width",
                    FALLBACK_MAX_WIDTH,
                )
            }

            return maxWidth
        }

        // The widest mode the monitor reports, not the one it is running at: a display driven below
        // its own maximum can still show the page at full size, and the caller clamps the result to
        // the window in GUI units anyway. GLFW lists a monitor's modes sorted, but by colour depth
        // first, so the maximum is taken rather than assumed to be the first or the last.
        var widest = monitor.currentMode.width
        for (index in 0 until monitor.modeCount) {
            widest = maxOf(widest, monitor.getMode(index).width)
        }

        val limit = floor(widest * WIDTH_SHARE_OF_MONITOR).toInt()
        if (limit != maxWidth) {
            WGPUMC.LOGGER.info(
                "wgpu: the video options page is limited to {} pixels on a {} pixel wide monitor",
                limit,
                widest,
            )
        }

        maxWidth = limit
        return limit
    }

    private fun alignX(x: Int): Int {
        return x + (width - getOptimalWidth()) / 2
    }

    private fun getHoveredOptionWidget(mouseX: Int, mouseY: Int): Widget? {
        for (i in optionWidgets.size - 1 downTo 0) {
            val widget = optionWidgets[i]
            if (widget.isMouseOver(mouseX, mouseY)) {
                return widget
            }
        }
        return null
    }

    private fun <T : Widget> add(widget: T): T {
        if (widget is IOptionWidget) {
            optionWidgets.add(widget)
        } else {
            widgets.add(widget)
        }
        return widget
    }

    // The background is drawn by `super.render` rather than here, which is where 1.21.1 draws it:
    // `Screen#render` is the overridable method and its own body opens with `renderBackground`. The
    // 26.1 version of this file does the opposite because that version moved the call into a final
    // wrapper - see the class comment.
    override fun render(context: GuiGraphics, mouseX: Int, mouseY: Int, delta: Float) {
        // A window that was dragged to another display is laid out again for *that* display's width.
        // The rows are built in `init`, so a new limit has to reach it rather than waiting for the
        // next resize or page switch - and the check is two field reads until the window moves.
        val widthBefore = maxWidth
        monitorWidthLimit()
        if (maxWidth != widthBefore) {
            init()
        }

        super.render(context, mouseX, mouseY, delta)

        val optionWidget = getHoveredOptionWidget(mouseX, mouseY)
        if (optionWidget is IOptionWidget) {
            hoveredOption = optionWidget.getOption()

            // The tooltip sizes and places itself from the row's rectangle and the region it was
            // confined to: it is drawn under the row where there is room for it and over it where
            // there is not, so a row near the bottom of the list still shows a whole description.
            tooltipWidget.anchorTo(optionWidget)
        } else {
            hoveredOption = null
        }

        // **Real seconds, not ticks.** `delta` is the tick's partial time, so dividing it by 20 gave
        // an animation whose speed depended on the frame rate: at fifteen frames a second the tooltip
        // took seconds to appear and the page-switch fade crawled, which reads as a tooltip that does
        // not exist at all. This is the time between two renders, whatever the frame rate - capped so
        // that a stall (a world loading behind the screen) does not make everything jump.
        val now = System.nanoTime()
        val deltaSeconds = if (lastRenderNanos == 0L) 0.0f else (
            (now - lastRenderNanos) / 1_000_000_000.0
            ).toFloat().coerceAtMost(0.25f)
        lastRenderNanos = now
        animation = Mth.clamp(animation + deltaSeconds * 6.0, 0.0, 1.0)

        val renderer = WidgetRenderer(context)
        if (animation < 1.0) {
            renderer.pushAlpha(1.0f - animation)
            for (widget in previousOptionWidgets) {
                widget.render(renderer, mouseX, mouseY, deltaSeconds)
            }
            renderer.popAlpha()
        }

        renderer.pushAlpha(animation)
        for (widget in optionWidgets) {
            widget.render(renderer, mouseX, mouseY, deltaSeconds)
        }
        renderer.popAlpha()

        for (widget in widgets) {
            widget.render(renderer, mouseX, mouseY, deltaSeconds)
        }

        renderRestartNotice(renderer)
    }

    /**
     * Warns that some of what has been changed only takes effect on the next launch.
     *
     * The tooltip already marks each individual setting with "* Requires restart", but that only
     * shows up while hovering and disappears as soon as the value is applied. The renderer's
     * backend and vsync fall into this category, and a player who switched the backend and saw
     * nothing change would reasonably conclude the switch did nothing at all.
     */
    private fun renderRestartNotice(renderer: WidgetRenderer) {
        val message = when {
            pages.hasPendingRestartChanges() -> Component.translatable("wgpu_mc.notice.restart_pending")
            pages.hasAppliedRestartChanges() -> Component.translatable("wgpu_mc.notice.restart_applied")
            else -> return
        }

        val y = buttonRowY - renderer.textHeight() - 4
        val textWidth = renderer.textWidth(message)
        val x = alignX(getOptimalWidth() - 8 - textWidth)

        renderer.text(message, x, y, Widget.RED)
    }

    // 1.21.1's mouse entry points are the `(double, double, int)` triple that 26.1 replaced with
    // `MouseButtonEvent` records; the widget layer already takes doubles, so this is only the
    // signature.
    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        for (i in widgets.size - 1 downTo 0) {
            val widget = widgets[i]
            if (widget.mouseClicked(mouseX, mouseY, button)) {
                draggingWidget = widget
                return true
            }
        }
        for (i in optionWidgets.size - 1 downTo 0) {
            val widget = optionWidgets[i]
            if (widget.mouseClicked(mouseX, mouseY, button)) {
                draggingWidget = widget
                return true
            }
        }
        return super.mouseClicked(mouseX, mouseY, button)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        draggingWidget?.let {
            val handled = it.mouseReleased(mouseX, mouseY, button)
            draggingWidget = null
            if (handled) return true
        }

        for (widget in widgets) {
            if (widget.mouseReleased(mouseX, mouseY, button)) {
                return true
            }
        }
        for (widget in optionWidgets) {
            if (widget.mouseReleased(mouseX, mouseY, button)) {
                return true
            }
        }
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        draggingWidget?.let {
            return it.mouseDragged(mouseX, mouseY, button, dragX, dragY)
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseMoved(mouseX: Double, mouseY: Double) {
        for (widget in widgets) {
            widget.mouseMoved(mouseX, mouseY)
        }
        for (widget in optionWidgets) {
            widget.mouseMoved(mouseX, mouseY)
        }
        super.mouseMoved(mouseX, mouseY)
    }

    override fun onClose() {
        Minecraft.getInstance().setScreen(parent)
    }

    /**
     * Writes the vanilla options to `options.txt`, which is what the screen they replace does.
     *
     * `OptionsSubScreen#removed` calls `Options#save`, and this screen is reached through a mixin
     * instead of by replacing that class - so nothing saved them. A value changed here lived only in
     * memory until the game exited cleanly, and a launch that ended any other way (a crash, a killed
     * process, which is how this renderer is usually restarted) came back with the old value, as if
     * the change had never been made.
     *
     * Called on apply and on close, because those are the two moments the player believes the change
     * has been committed.
     */
    private fun saveVanillaOptions() {
        Minecraft.getInstance().options.save()
    }

    override fun removed() {
        saveVanillaOptions()
        super.removed()
    }
}
