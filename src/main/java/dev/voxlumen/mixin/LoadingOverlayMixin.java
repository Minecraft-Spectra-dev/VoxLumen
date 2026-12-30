package dev.voxlumen.mixin;

import dev.voxlumen.LoadingSplash;
import dev.voxlumen.Pipelines;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.server.packs.resources.ReloadInstance;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Keep startup responsive while resource loading and pipeline creation overlap. */
@Mixin(LoadingOverlay.class)
abstract class LoadingOverlayMixin {
    @Shadow @Final private Minecraft minecraft;
    @Shadow @Final private ReloadInstance reload;
    @Shadow @Final private boolean fadeIn;
    @Unique private boolean vl$waiting;
    @Unique private LoadingSplash vl$splash;

    // tick() checks the reload first. onFinish can start a world directly,
    // so defer the callback, not just the visual fade or the first world draw.
    @Inject(method="isReadyToFadeOut", at=@At("RETURN"), cancellable=true)
    private void vl$awaitShaders(CallbackInfoReturnable<Boolean> cir) {
        boolean wait = cir.getReturnValueZ() && Pipelines.pending() && !reload.done().isCompletedExceptionally();
        vl$waiting = wait && !fadeIn && !minecraft.isGameLoadFinished();
        if (wait) cir.setReturnValue(false);
    }

    // Only insert an extra layer while compilation is holding up the initial
    // reload. Leave the background, logo, progress bar and fade hooks to the
    // game and splash-screen mods such as Puzzle.
    @Inject(method="extractRenderState", at=@At("RETURN"))
    private void vl$drawCompilation(GuiGraphicsExtractor graphics, CallbackInfo ci) {
        if (!vl$waiting || !Pipelines.compiling()) return;
        if (vl$splash == null) vl$splash = new LoadingSplash(minecraft.options.languageCode);
        vl$splash.draw(graphics);
    }
}
