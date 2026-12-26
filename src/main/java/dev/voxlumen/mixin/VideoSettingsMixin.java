package dev.voxlumen.mixin;

import dev.voxlumen.SettingsScreen;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Append a native list entry without capturing any key or intercepting the HUD. */
@Mixin(VideoSettingsScreen.class)
abstract class VideoSettingsMixin extends OptionsSubScreen {
    protected VideoSettingsMixin(Screen parent,Options options,Component title) { super(parent,options,title); }
    @Inject(method="addOptions",at=@At("HEAD"))
    private void vl$options(CallbackInfo ci) {
        var button=Button.builder(SettingsScreen.titleText(), b ->
                minecraft.gui.setScreen(new SettingsScreen(this,options))).width(310).build();
        list.addBig(button);
    }
}
