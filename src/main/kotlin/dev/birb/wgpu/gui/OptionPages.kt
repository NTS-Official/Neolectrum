package dev.birb.wgpu.gui

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import dev.birb.wgpu.WGPUMC
import dev.birb.wgpu.backend.DisplayMode
import dev.birb.wgpu.gui.options.*
import dev.birb.wgpu.gui.widgets.HeadingWidget
import dev.birb.wgpu.gui.widgets.Widget
import dev.birb.wgpu.rust.RendererSettings
import dev.birb.wgpu.rust.WgpuNative
import net.minecraft.client.AttackIndicatorStatus
import net.minecraft.client.CloudStatus
import net.minecraft.client.GraphicsStatus
import net.minecraft.client.Minecraft
import net.minecraft.client.ParticleStatus
import net.minecraft.client.PrioritizeChunkUpdates
import net.minecraft.client.resources.language.I18n
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.contents.TranslatableContents

/**
 * The three pages of the video options screen.
 *
 * Ported from 26.1. The 1.21.1 differences are all in the rows that name a vanilla option, because
 * the game's own settings changed between the two versions:
 *
 *  - `GraphicsStatus` is what 1.21.1 has where 26.1 has `GraphicsPreset`, and its caption key is
 *    `options.graphics` (26.1 renamed it to `options.graphics.preset`, and Minecraft strips
 *    deprecated keys from language files, so the 26.1 spelling would resolve to nothing here);
 *  - 1.21.1 has no `inactivityFpsLimit`, `textureFiltering`, `maxAnisotropy`, `cloudRange`,
 *    `weatherRadius` or `cutoutLeaves`, so those rows are not drawn - they are not options this
 *    game has, and inventing a range for one would be a control that changes nothing;
 *  - every enum's caption is `Component.translatable(getKey())` rather than `caption()`, which is
 *    the same key under the 1.21.1 name for it.
 *
 * The renderer's own page is unchanged: it is built from the schema Rust serialises, so it holds
 * exactly the settings the renderer has, whatever the game underneath is.
 */
class OptionPages : Iterable<OptionPages.Page> {
    private val pages: MutableList<Page> = ArrayList()

    init {
        pages.add(createGeneral())
        pages.add(createElectrum())
        pages.add(createQuality())
        reportMissingTranslations()
    }

    /**
     * Names every key the screen asks for that the loaded language does not have.
     *
     * A key that resolves to nothing is drawn as itself, so a row whose translation went missing is
     * labelled `options.graphics` - and there is no compile error to catch it, because the key is a
     * string on both sides of the lookup. This is not hypothetical: vanilla renames these keys
     * between versions and puts the old ones in `assets/minecraft/lang/deprecated.json`'s `removed`
     * list, which `DeprecatedTranslationsInfo` *strips* from every language file, so the old key
     * resolves to nothing in every language, including the ones that still spell it out.
     *
     * A key that carries a fallback is skipped, because falling back is what this mod's own
     * descriptions do on purpose - see `OptionText`. What is left is exactly the keys that are
     * supposed to resolve, which is what makes this worth a warning rather than a debug line.
     */
    private fun reportMissingTranslations() {
        if (!TRANSLATIONS_REPORTED.compareAndSet(false, true)) {
            return
        }

        val missing = LinkedHashSet<String>()

        fun check(component: Component) {
            val contents = component.contents
            if (contents !is TranslatableContents) return
            if (contents.fallback != null) return
            if (!I18n.exists(contents.key)) missing.add(contents.key)
        }

        for (page in pages) {
            check(page.name)

            for (group in page) {
                for (entry in group) {
                    when (entry) {
                        is Entry.Heading -> check(entry.text)
                        is Entry.Setting -> {
                            check(entry.option.name)
                            check(entry.option.tooltip)
                        }
                    }
                }
            }
        }

        if (missing.isNotEmpty()) {
            WGPUMC.LOGGER.warn(
                "wgpu: {} key(s) the options screen asks for are not in the loaded language, so " +
                    "those rows show the key itself: {}",
                missing.size,
                missing.joinToString(", "),
            )
        }
    }

    fun getDefault(): Page = pages[0]

    private var appliedRestartChanges = false

    fun isChanged(): Boolean = pages.any { it.isChanged() }

    /**
     * Whether anything that has been edited only takes effect on the next launch.
     *
     * The renderer's own settings mostly work this way: the graphics backend, for instance, picks
     * the wgpu instance, the adapter and every resource underneath them, and none of that can be
     * swapped out while the game is running.
     */
    fun hasPendingRestartChanges(): Boolean = pages.any { it.hasPendingRestartChanges() }

    /**
     * Whether anything that has been applied - as opposed to merely edited - only takes effect on
     * the next launch. Read after [apply], so the notice survives the edit being committed.
     */
    fun hasAppliedRestartChanges(): Boolean = appliedRestartChanges

    fun apply() {
        if (hasPendingRestartChanges()) appliedRestartChanges = true

        // The renderer's settings go back as **one document**, and it holds every row on every page
        // that names one - not the rows of the page being applied.
        //
        // That is the renderer's design rather than a convenience here: the document *is* its config,
        // every field of it has a serde default, and `sendSettings` parses what it is given as the
        // whole thing - so a page that sent only its own rows would silently reset every setting on
        // the other pages. See `Page.apply`, which does not send.
        val rendererOptions = pages.flatMap { it.rendererOptions() }

        if (rendererOptions.isNotEmpty()) {
            val json = withSettingsTheScreenDoesNotDraw(
                GSON.toJson(rendererOptions, SETTINGS_TYPE_TOKEN.type)
            )

            if (!WgpuNative.sendSettings(json)) {
                // Nothing is applied on a failed save: half of an Apply is worse than none of it, and
                // the values the screen is showing are still the ones the player asked for.
                WGPUMC.LOGGER.error("Failed to save the renderer settings")
                return
            }

            // `sendSettings` applies what it can immediately - `vsync` reconfigures the swapchain and
            // the debug switches are read on the next draw - so by the time this returns, the
            // renderer is already running with the new values.
            syncVanillaVsync(rendererOptions)
        }

        pages.forEach { it.apply() }
    }

    /**
     * Puts back the settings the screen never draws, so that an apply does not reset them.
     *
     * The document is the renderer's config file and every field of it has a serde default, so a
     * key that is not in what this screen sends is written back as its *default*. Exactly one
     * setting is in that position: `fullscreen_mode` belongs to [DisplayMode] and is drawn on the
     * General page, where the row edits the mode through the native call rather than through the
     * document - which is why it is skipped on the renderer's own page
     * ([DRAWN_ELSEWHERE]) and would otherwise be reset to `Off` by every Apply of anything else.
     *
     * Carrying the renderer's current value rather than a value invented here is what keeps the two
     * sides agreeing: the value is read back from the same document that is about to be replaced.
     */
    private fun withSettingsTheScreenDoesNotDraw(document: String): String {
        val sent = JsonParser.parseString(document).asJsonObject
        val current = runCatching {
            JsonParser.parseString(WgpuNative.getSettings()).asJsonObject
        }.getOrNull() ?: return document

        var carried = 0
        for ((key, value) in current.entrySet()) {
            if (!sent.has(key)) {
                sent.add(key, value)
                carried++
            }
        }

        if (carried > 0) {
            WGPUMC.LOGGER.debug(
                "wgpu: carried {} setting(s) this screen does not draw through the apply",
                carried,
            )
        }

        return sent.toString()
    }

    fun undo() = pages.forEach { it.undo() }

    override fun iterator(): Iterator<Page> = pages.iterator()

    private fun createGeneral(): Page {
        val page = Page(Component.translatable("wgpu_mc.page.general"))
        val mc = Minecraft.getInstance()
        val options = mc.options

        // The slider behaviour of a vanilla row comes from the option itself (`Option.Builder
        // .setOption` picks it up), so the range written here is only what would be used if that
        // ever came back empty - but it should still be the option's own range rather than one that
        // looks plausible: `simulationDistance` really does go to 32 on a machine with the memory
        // for it, and `framerateLimit` really is 10..260 in tens.
        page.add(IntOption.Builder()
            .setName(Component.translatable("options.renderDistance"))
            .setOption(options.renderDistance())
            .setFormatter { integer -> Component.translatable("options.chunks", integer) }
            .setRange(2, 32)
            .build())

        page.add(IntOption.Builder()
            .setName(Component.translatable("options.simulationDistance"))
            .setOption(options.simulationDistance())
            .setFormatter { integer -> Component.translatable("options.chunks", integer) }
            .setRange(5, 32)
            .build())

        page.add(IntOption.Builder()
            .setName(Component.translatable("options.gamma"))
            .setAccessors(
                { (options.gamma().get() * 100).toInt() },
                { integer -> options.gamma().set(integer / 100.0) }
            )
            .setFormatter { integer ->
                when (integer) {
                    0 -> Component.translatable("options.gamma.min")
                    50 -> Component.translatable("options.gamma.default")
                    100 -> Component.translatable("options.gamma.max")
                    else -> Component.literal("$integer%")
                }
            }
            .setRange(0, 100)
            .build())

        page.space()
        page.add(IntOption.Builder()
            .setName(Component.translatable("options.guiScale"))
            // 1.21.1 calls the rebuild `resizeDisplay`; 26.1 renamed it to `resizeGui`.
            .setOption(options.guiScale()) { mc.resizeDisplay() }
            .setFormatter { integer ->
                // Vanilla's own word for it, which every language already has.
                if (integer == 0) Component.translatable("options.guiScale.auto")
                else Component.literal("${integer}x")
            }
            .setRange(0, 4)
            .build())

        // **The window mode, in place of the game's fullscreen checkbox.** Three states rather than
        // the game's two, because `VideoOptions#fullscreen` is a boolean whose handler calls
        // `Window#toggleFullScreen` - it can only mean the game's own fullscreen or windowed, and
        // there is no third state for a window that covers the monitor without owning the display
        // mode.
        //
        // `options.fullscreen()` itself is left alone and still written by the game's F11 handler, so
        // the value in `options.txt` keeps meaning what it always did. The mode is this renderer's
        // setting, stored in its own config; the row is the one the game's checkbox used to occupy,
        // under the same caption, so a player finds it where they always did.
        page.add(EnumOption.Builder(DisplayMode.Mode::class.java)
            .setName(Component.translatable("options.fullscreen"))
            .setTooltip(Component.translatable("wgpu_mc.option.fullscreen_mode.tooltip"), false)
            .setAccessors(
                { DisplayMode.Mode.current() },
                { mode -> WgpuNative.setFullscreenMode(mode.ordinal) }
            )
            .setFormatter { mode -> Component.translatable(mode.langKey()) }
            .build())

        // Vanilla's VSync toggle is deliberately not offered here. Its only effect on this backend
        // would be through `GpuDevice#setVsync`, which this renderer ignores on purpose - the
        // present mode belongs to the Electrum tab's `vsync` setting, which applies without a
        // restart. The vanilla option itself is kept in step with that setting, because other mods
        // and the F3 overlay read it, but leaving a switch in the list that changes nothing would
        // be worse than leaving it out.

        page.add(IntOption.Builder()
            .setName(Component.translatable("options.framerateLimit"))
            .setOption(options.framerateLimit())
            .setFormatter { integer ->
                if (integer == 260) Component.translatable("options.framerateLimit.max")
                else Component.literal(integer.toString())
            }
            // Vanilla stores this one as 1..26 and shows it as 10..260, so its slider only ever
            // produces multiples of ten - asking for 5 was a value the option rejected outright.
            .setRange(10, 260)
            .setStep(10)
            .build())

        // 1.21.1 has no `inactivityFpsLimit`: the option, and the throttling it configures, arrived
        // in 1.21.2. The row is therefore absent rather than pointed at something that does not
        // exist - the alternative would be a switch that changes nothing.

        page.space()
        page.add(BoolOption.Builder()
            .setName(Component.translatable("options.viewBobbing"))
            .setOption(options.bobView())
            .build())

        page.add(EnumOption.Builder(AttackIndicatorStatus::class.java)
            .setName(Component.translatable("options.attackIndicator"))
            .setOption(options.attackIndicator())
            .setFormatter { status -> Component.translatable(status.getKey()) }
            .build())

        page.add(BoolOption.Builder()
            .setName(Component.translatable("options.autosaveIndicator"))
            .setOption(options.showAutosaveIndicator())
            .build())

        // **How much the menu background is blurred, which reaches this screen as well as the game's own.**
        // It is pure interface code - no picture the renderer draws depends on it - and this screen already
        // gets the game's background through `Screen#renderBackground`, which is what applies the blur, so
        // the row is the whole of it. Vanilla lists the same option on the Accessibility page too, which
        // this backend does not replace, so a player can reach it from either place.
        page.add(IntOption.Builder()
            .setName(Component.translatable("options.accessibility.menu_background_blurriness"))
            .setOption(options.menuBackgroundBlurriness())
            .setFormatter { amount ->
                if (amount == 0) Component.translatable("options.off")
                else Component.literal(amount.toString())
            }
            .build())

        return page
    }

    private fun createElectrum(): Page {
        val page = Page(Component.translatable("wgpu_mc.page.electrum"))
        val rustSettings = WgpuNative.getSettings()
        val options: List<Option<*>> = GSON.fromJson(rustSettings, SETTINGS_TYPE_TOKEN.type)

        // Which settings belong to a section is the renderer's answer, not this side's: the schema
        // marks the debug switches with a section name, and the page draws the heading when it
        // reaches the first one of them. A blank row goes above the heading, so it reads as a break
        // in the list rather than as a label on the setting before it.
        var section: String? = null
        for (option in options) {
            // A setting this screen draws on another page is skipped here: one row, one place. The
            // animated-texture switch is on the Quality page, next to the graphics preset it is a
            // sibling of, and the window mode is on the General page, where the game's fullscreen
            // checkbox used to be - neither must also appear at the bottom of this list.
            if (option.setting in DRAWN_ELSEWHERE) {
                continue
            }

            val optionSection = SETTINGS_STRUCTURE[option.setting]?.section

            if (optionSection != null && optionSection != section) {
                section = optionSection
                page.blankRow()
                page.header(Component.translatableWithFallback(OptionText.sectionKey(optionSection), optionSection))
            }

            page.add(option)
        }

        return page
    }

    private fun createQuality(): Page {
        val page = Page(Component.translatable("wgpu_mc.page.quality"))
        val options = Minecraft.getInstance().options

        // 1.21.1's option is `graphicsMode()`, of `GraphicsStatus`, and its caption key is
        // `options.graphics` - 26.1 renamed both. The row offers all three of the values this game
        // has, including Fabulous: the 26.1 branch hides that one because its post chain cannot be
        // bound yet, and the clamp that hid it is a separate mixin this port was asked to leave out.
        page.add(EnumOption.Builder(GraphicsStatus::class.java)
            .setName(Component.translatable("options.graphics"))
            .setOption(options.graphicsMode())
            .setFormatter { graphicsStatus -> Component.translatable(graphicsStatus.getKey()) }
            .build())

        page.space()
        page.add(EnumOption.Builder(CloudStatus::class.java)
            .setName(Component.translatable("options.renderClouds"))
            .setOption(options.cloudStatus())
            .setFormatter { cloudStatus -> Component.translatable(cloudStatus.getKey()) }
            .build())

        page.add(EnumOption.Builder(ParticleStatus::class.java)
            .setName(Component.translatable("options.particles"))
            .setOption(options.particles())
            .setFormatter { particleStatus -> Component.translatable(particleStatus.getKey()) }
            .build())

        // The renderer's own row on this page: whether the block textures Minecraft animates - fire,
        // lava, the campfire - move on the terrain this renderer draws. A quality choice, and it sits
        // with the ones the graphics preset moves.
        //
        // It is the only row here that is not Minecraft's, which is what makes this page a *mixed*
        // one: see `OptionPages.apply` for why that matters to how the settings are sent, and
        // `DRAWN_ELSEWHERE` for why the Neolectrum page skips it.
        val animatedTextures = rendererSetting(ANIMATED_TEXTURES)

        if (animatedTextures == null) {
            // Not fatal, and not silent: a row that is missing because the renderer's schema did not
            // arrive is otherwise a setting that looks like it does not exist.
            WGPUMC.LOGGER.warn(
                "wgpu: the renderer has no `{}` setting to draw on the Quality page",
                ANIMATED_TEXTURES,
            )
        } else {
            page.add(animatedTextures)
        }

        page.add(BoolOption.Builder()
            .setName(Component.translatable("options.ao"))
            .setOption(options.ambientOcclusion())
            .build())

        page.add(IntOption.Builder()
            .setName(Component.translatable("options.biomeBlendRadius"))
            .setOption(options.biomeBlendRadius())
            .setFormatter { integer -> Component.translatable("options.biomeBlendRadius.${integer * 2 + 1}") }
            .setRange(0, 7)
            .build())

        page.space()
        page.add(IntOption.Builder()
            .setName(Component.translatable("options.entityDistanceScaling"))
            .setAccessors(
                { (options.entityDistanceScaling().get() * 100).toInt() },
                { integer -> options.entityDistanceScaling().set(integer / 100.0) }
            )
            .setFormatter { integer -> Component.literal("$integer%") }
            .setRange(50, 500)
            .setStep(25)
            .build())

        page.add(BoolOption.Builder()
            .setName(Component.translatable("options.entityShadows"))
            .setOption(options.entityShadows())
            .build())

        page.space()
        page.add(IntOption.Builder()
            .setName(Component.translatable("options.mipmapLevels"))
            .setOption(options.mipmapLevels())
            .setFormatter { integer -> Component.literal("${integer}x") }
            .setRange(0, 4)
            .build())

        // **Where a chunk rebuild goes when the player is waiting on one.** The row is Minecraft's and
        // Minecraft's own section dispatcher reads it - the same dispatcher that hands this renderer
        // its sections - so the choice reaches this side along the path it already had: a rebuild the
        // option defers is a rebuild this side is asked for later.
        page.add(EnumOption.Builder(PrioritizeChunkUpdates::class.java)
            .setName(Component.translatable("options.prioritizeChunkUpdates"))
            .setOption(options.prioritizeChunkUpdates())
            .setFormatter { updates -> Component.translatable(updates.getKey()) }
            .build())

        // The rows 26.1 draws here that 1.21.1 has no option for, named so that the gap is a
        // decision rather than an oversight:
        //
        //  - `options.renderCloudsDistance`, `options.weatherRadius` and `options.cutoutLeaves` are
        //    options that arrived after 1.21.1;
        //  - `options.textureFiltering` and `options.maxAnisotropy`, the pair the disabled-row
        //    plumbing exists for on 26.1, likewise: 1.21.1 has one `mipmapLevels` slider instead.
        //
        // `options.improvedTransparency` and `options.vignette` are post-processing this backend
        // cannot run either way, which is why 26.1 does not draw them either.

        return page
    }

    /**
     * One page of the options screen, as a list of rows in groups.
     *
     * A group is what a `space()` starts: the rows in it are drawn together, and the screen leaves a
     * small gap between groups.
     */
    class Page(val name: Component) : Iterable<List<OptionPages.Entry>> {
        private val groups: MutableList<MutableList<Entry>> = ArrayList()

        init {
            space()
        }

        fun add(option: Option<*>) = add(Entry.Setting(option))

        fun add(entry: Entry) {
            groups[groups.size - 1].add(entry)
        }

        /** A sub-heading over the settings that follow it. */
        fun header(text: Component) = add(Entry.Heading(text))

        /** A row of nothing, which is what separates a section from the setting above it. */
        fun blankRow() = add(Entry.Heading(Component.empty()))

        fun space() {
            groups.add(ArrayList())
        }

        fun isChanged(): Boolean = options().any { it.isChanged() }

        fun hasPendingRestartChanges(): Boolean =
            options().any { it.isChanged() && it.requiresRestart }

        /** Every row on this page that carries one of the renderer's settings. */
        fun rendererOptions(): List<Option<*>> = options().filter { it.setting != null }

        /**
         * Commits this page's edits.
         *
         * The renderer's settings are *sent* by [OptionPages.apply], which is the only place that sees
         * every page and can build one complete document; this applies the rows, whichever side of the
         * bridge they belong to.
         */
        fun apply() {
            // What changed is read before it is applied and reported after, because the two can
            // disagree: a vanilla option that refuses a value logs an error of its own and keeps the
            // one it had, and the row used to go on showing the value that was asked for. The line
            // below names what was applied and what each setting is *after* applying it.
            val changed = options().filter { it.isChanged() }

            options().forEach { it.apply() }

            // Then every row is read back, because applying one can change others: a graphics preset
            // sets a dozen options at once, and a page that went on showing the values from before
            // would be lying about the game it is editing.
            options().forEach { it.resync() }

            if (changed.isNotEmpty()) {
                WGPUMC.LOGGER.info(
                    "wgpu: applied {} video option(s): {}",
                    changed.size,
                    changed.joinToString(", ") { "${it.name.string}=${it.get()}" },
                )
            }
        }

        fun undo() = options().forEach { it.undo() }

        override fun iterator(): Iterator<List<Entry>> = groups.iterator()

        /** Every setting on the page, in the order the rows appear. Headings contribute none. */
        private fun options(): List<Option<*>> = groups.flatten().flatMap { it.options }
    }

    /**
     * One row of a page: a setting, or a heading over the settings below it.
     *
     * The screen draws rows rather than options so that a section can be part of the list while
     * still being nothing the player can set - see [Heading].
     */
    sealed interface Entry {
        fun createWidget(x: Int, y: Int, width: Int): Widget

        /** The settings this row contributes, which is none for a heading. */
        val options: List<Option<*>>

        class Setting(val option: Option<*>) : Entry {
            override fun createWidget(x: Int, y: Int, width: Int): Widget =
                option.createWidget(x, y, width)

            override val options: List<Option<*>> get() = listOf(option)
        }

        class Heading(val text: Component) : Entry {
            override fun createWidget(x: Int, y: Int, width: Int): Widget =
                HeadingWidget(x, y, width, text)

            override val options: List<Option<*>> get() = emptyList()
        }
    }

    companion object {
        private val SETTINGS_STRUCTURE_TYPE_TOKEN = object : TypeToken<Map<String, RustOptionInfo>>() {}
        private val SETTINGS_TYPE_TOKEN = object : TypeToken<List<Option<*>>>() {}

        /** The missing-translation report is worth one line per session, not one per screen. */
        private val TRANSLATIONS_REPORTED = java.util.concurrent.atomic.AtomicBoolean()

        /** The name the renderer's animated-texture setting has in the schema. */
        private const val ANIMATED_TEXTURES = "animated_textures"

        /**
         * The window-mode setting's name in the renderer's schema.
         *
         * Skipped on this mod's own page because **it is drawn on Minecraft's half of the screen**:
         * the General page's row, built from [DisplayMode], replaces the game's fullscreen checkbox.
         * The value is still this renderer's - it lives in `config/wgpu-mc-renderer.json`, not in
         * `options.txt` - and `OptionPages.apply` carries it back through an apply so that the
         * config file keeps it (see `withSettingsTheScreenDoesNotDraw`).
         */
        const val WINDOW_MODE_SETTING = "fullscreen_mode"

        /**
         * The renderer settings this screen draws somewhere other than the Neolectrum page.
         *
         * One row belongs in one place, and the renderer's schema has no way to say *where* a setting
         * is drawn beyond the section heading it sits under on that page - so a setting that belongs
         * next to the graphics preset is named here and skipped there. The list is short by design: it
         * is the exception, and a second entry is a second thing to keep in step.
         */
        private val DRAWN_ELSEWHERE = setOf(ANIMATED_TEXTURES, WINDOW_MODE_SETTING)

        /**
         * One of the renderer's settings, as a row, for a page that is not the renderer's own.
         *
         * Read through the same deserializer the Neolectrum page uses, from the same document: the
         * name, the tooltip and the values are the ones the renderer's schema gives them, and there is
         * only one way to read them. `null` when the document has no such setting - see the caller,
         * which says so in the log rather than drawing nothing.
         */
        private fun rendererSetting(name: String): Option<*>? {
            val settings: List<Option<*>> =
                GSON.fromJson(WgpuNative.getSettings(), SETTINGS_TYPE_TOKEN.type)

            return settings.firstOrNull { it.setting == name }
        }

        private val GSON = GsonBuilder()
            .registerTypeAdapter(SETTINGS_TYPE_TOKEN.type, Option.OptionSerializerDeserializer())
            .create()

        val SETTINGS_STRUCTURE: Map<String, RustOptionInfo> = GSON.fromJson(
            WgpuNative.getSettingsStructure(),
            SETTINGS_STRUCTURE_TYPE_TOKEN.type
        )

        /** The name the renderer's own vsync setting has in the schema. */
        private const val VSYNC_SETTING = "vsync"

        /**
         * Copies the renderer's `vsync` setting into Minecraft's own option of the same name.
         *
         * The vanilla option no longer decides anything here - the renderer's setting does, and it
         * applies without a restart - but it is not private to this mod: the F3 overlay prints
         * "vsync" from `options.enableVsync()`, and other mods read it to know whether frames are
         * being synced. Leaving it at a stale value would make both lie, so it follows ours.
         *
         * Called on apply and once at client setup, so the two agree before the first frame.
         */
        fun syncVanillaVsync(options: List<Option<*>>? = null) {
            val enabled = options?.firstOrNull { it.setting == VSYNC_SETTING }?.get() as? Boolean
                ?: rendererVsyncSetting()

            if (Minecraft.getInstance().options.enableVsync().get() != enabled) {
                Minecraft.getInstance().options.enableVsync().set(enabled)
                WGPUMC.LOGGER.info(
                    "wgpu: vsync is {}; Minecraft's own option of the same name follows it",
                    enabled,
                )
            }
        }

        /** The `vsync` value the renderer is running with, read back from its settings. */
        private fun rendererVsyncSetting(): Boolean =
            RendererSettings.bool(VSYNC_SETTING) ?: true
    }
}
