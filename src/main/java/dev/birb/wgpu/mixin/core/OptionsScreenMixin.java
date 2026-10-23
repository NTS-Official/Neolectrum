package dev.birb.wgpu.mixin.core;

import dev.birb.wgpu.gui.OptionPageScreen;
import java.util.function.Supplier;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Replaces the button that opens the game's video settings with one that opens this mod's screen.
 *
 * The game's screen is left exactly as it is, and is still reachable - nothing else is redirected -
 * but the button a player presses is the one that offers the renderer's settings too. Doing it here,
 * at the button, rather than by replacing {@code VideoSettingsScreen}, is what keeps the vanilla
 * screen working for anything that constructs it directly.
 *
 * {@code VIDEO} is the label the button is built with, and it is what identifies the row: the method
 * the injection sits on builds six other buttons the same way, and replacing them all would take the
 * sound, language and accessibility screens with it.
 */
@Mixin(OptionsScreen.class)
public abstract class OptionsScreenMixin {
    @Shadow
    @Final
    private static Component VIDEO;

    @Inject(method = "openScreenButton", at = @At("HEAD"), cancellable = true)
    private void wgpuMc$replaceVideoOptionsScreen(Component title, Supplier<Screen> screen,
            CallbackInfoReturnable<Button> cir) {
        if (!VIDEO.equals(title)) {
            return;
        }

        Screen parent = (Screen) (Object) this;
        cir.setReturnValue(Button.builder(VIDEO, button -> parent.getMinecraft().setScreen(new OptionPageScreen(parent))).build());
    }
}
