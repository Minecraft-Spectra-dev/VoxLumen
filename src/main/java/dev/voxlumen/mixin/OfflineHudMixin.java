package dev.voxlumen.mixin;

import dev.voxlumen.OfflineProgress;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Hud.class)
abstract class OfflineHudMixin {
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void vl$offlineProgress(GuiGraphicsExtractor g, CallbackInfo ci) {
        var progress = OfflineProgress.current();
        if (progress != null) progress.draw(g, Minecraft.getInstance());
    }
}
