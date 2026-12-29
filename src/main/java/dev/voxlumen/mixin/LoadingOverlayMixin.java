package dev.voxlumen.mixin;

import dev.voxlumen.Pipelines;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.server.packs.resources.ReloadInstance;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Keep startup responsive while resource loading and pipeline creation overlap. */
@Mixin(LoadingOverlay.class)
abstract class LoadingOverlayMixin {
    @Shadow @Final private ReloadInstance reload;

    // tick() checks the reload first. onFinish can start a world directly,
    // so defer the callback, not just the visual fade or the first world draw.
    @Inject(method="isReadyToFadeOut", at=@At("RETURN"), cancellable=true)
    private void vl$awaitShaders(CallbackInfoReturnable<Boolean> cir) {
        if (Pipelines.pending() && !reload.done().isCompletedExceptionally()) cir.setReturnValue(false);
    }
}
