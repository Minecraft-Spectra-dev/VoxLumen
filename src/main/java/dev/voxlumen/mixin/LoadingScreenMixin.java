package dev.voxlumen.mixin;

import dev.voxlumen.Pipelines;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelLoadingScreen.class)
abstract class LoadingScreenMixin {
    // A replacement for the startup overlay can bypass its completion
    // callback. Only defer automatic entry, never an explicit disconnect.
    @Inject(method="tick",at=@At(value="INVOKE",
            target="Lnet/minecraft/client/gui/screens/LevelLoadingScreen;onClose()V"),cancellable=true)
    private void vl$waitForShaders(CallbackInfo ci) {
        if (Pipelines.pending()) ci.cancel();
    }
}
