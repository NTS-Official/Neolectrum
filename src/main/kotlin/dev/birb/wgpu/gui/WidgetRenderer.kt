package dev.birb.wgpu.gui

import it.unimi.dsi.fastutil.floats.FloatArrayList
import it.unimi.dsi.fastutil.floats.FloatStack
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FormattedText
import net.minecraft.util.FastColor
import net.minecraft.util.FormattedCharSequence

/**
 * Immediate-mode drawing helper on top of 1.21.1's [GuiGraphics].
 *
 * The 26.1 version of this file delegates to `GuiGraphicsExtractor#text` / `#textWithWordWrap`,
 * which that version replaced the old `GuiGraphics#drawString` API with. Here it is the other way
 * round: 1.21.1 has [GuiGraphics.drawString] and [GuiGraphics.drawWordWrap], so those are what the
 * helpers below call - the callers do not know which of the two an API version spells it as.
 */
class WidgetRenderer(private val context: GuiGraphics) {
    private val alphaStack: FloatStack = FloatArrayList()

    init {
        alphaStack.push(1.0f)
    }

    fun pushAlpha(alpha: Double) {
        alphaStack.push(alphaStack.peekFloat(0) * alpha.toFloat())
    }

    fun popAlpha() {
        alphaStack.popFloat()
    }

    fun rect(x1: Int, y1: Int, x2: Int, y2: Int, color: Int) {
        context.fill(x1, y1, x2, y2, applyAlpha(color))
    }

    /**
     * Clips everything drawn until [disableScissor] to the given rectangle.
     *
     * 1.21.1's `GuiGraphics` records the rectangle with the frame's own scissor state, so this is a
     * real clip rather than a promise: it is what lets a box that is too tall for the space it is
     * allowed to fill be cut off instead of drawn over what is below it.
     */
    fun enableScissor(x1: Int, y1: Int, x2: Int, y2: Int) {
        context.enableScissor(x1, y1, x2, y2)
    }

    fun disableScissor() {
        context.disableScissor()
    }

    fun text(text: String, x: Int, y: Int, color: Int) {
        context.drawString(font(), text, x, y, applyAlpha(color), false)
    }

    fun text(text: Component, x: Int, y: Int, color: Int) {
        context.drawString(font(), text, x, y, applyAlpha(color), false)
    }

    fun text(text: FormattedCharSequence, x: Int, y: Int, color: Int) {
        context.drawString(font(), text, x, y, applyAlpha(color), false)
    }

    fun wrappedText(text: Component, x: Int, y: Int, color: Int, maxWidth: Int) {
        context.drawWordWrap(font(), text, x, y, maxWidth, applyAlpha(color))
    }

    fun wrappedTextHeight(text: Component, maxWidth: Int): Int {
        return font().wordWrapHeight(text, maxWidth)
    }

    fun trimText(text: FormattedText, width: Int): FormattedText {
        return font().substrByWidth(text, width)
    }

    fun textWidth(text: String): Int = font().width(text)

    fun textWidth(text: Component): Int = font().width(text)

    fun textHeight(): Int = font().lineHeight

    private fun applyAlpha(color: Int): Int {
        return FastColor.ARGB32.color(
            (FastColor.ARGB32.alpha(color) * alphaStack.peekFloat(0)).toInt(),
            FastColor.ARGB32.red(color),
            FastColor.ARGB32.green(color),
            FastColor.ARGB32.blue(color)
        )
    }

    private fun font() = Minecraft.getInstance().font
}
