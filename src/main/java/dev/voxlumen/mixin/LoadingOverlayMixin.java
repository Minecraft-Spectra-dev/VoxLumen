package dev.voxlumen.mixin;

import dev.voxlumen.LoadingSplash;
import dev.voxlumen.Pipelines;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.server.packs.resources.ReloadInstance;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.IntSupplier;

/** Keep startup responsive while resource loading and pipeline creation overlap. */
@Mixin(LoadingOverlay.class)
abstract class LoadingOverlayMixin {
    @Shadow @Final private Minecraft minecraft;
    @Shadow @Final private ReloadInstance reload;
    @Shadow @Final private boolean fadeIn;
    @Shadow protected abstract float fadeOutAnim();
    @Unique private LoadingSplash vl$splash;

    @Inject(method = "registerTextures", at = @At("RETURN"))
    private static void vl$registerSplash(TextureManager textures, CallbackInfo ci) {
        LoadingSplash.register(textures);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vl$startup(CallbackInfo ci) {
        if (!fadeIn && !minecraft.isGameLoadFinished()) vl$splash = new LoadingSplash(minecraft.options.languageCode);
    }

    @Redirect(method = "extractRenderState", at = @At(value = "INVOKE", target = "Ljava/util/function/IntSupplier;getAsInt()I"))
    private int vl$background(IntSupplier vanilla) {
        return vl$splash != null ? 0xFF000000 : vanilla.getAsInt();
    }

    @Inject(method = "fadeOutAnim", at = @At("RETURN"), cancellable = true)
    private void vl$finishIntro(CallbackInfoReturnable<Float> cir) {
        if (vl$splash != null && cir.getReturnValueF() > 0 && !reload.done().isCompletedExceptionally()) {
            cir.setReturnValue(vl$splash.fadeOut(cir.getReturnValueF()));
        }
    }

    // Let vanilla clear the target and extract the screen beneath the fading background.
    @Inject(method = "extractRenderState", cancellable = true, at = @At(value = "FIELD", ordinal = 0,
            target = "Lnet/minecraft/client/gui/GuiPipeline;MOJANG_LOGO:Lnet/minecraft/client/gui/GuiPipeline;"))
    private void vl$drawSplash(GuiGraphicsExtractor g, CallbackInfo ci) {
        if (vl$splash == null) return;
        vl$splash.draw(g, reload, fadeOutAnim());
        ci.cancel();
    }

    // tick() checks the reload first. onFinish can start a world directly,
    // so defer the callback, not just the visual fade or the first world draw.
    @Inject(method="isReadyToFadeOut", at=@At("RETURN"), cancellable=true)
    private void vl$awaitShaders(CallbackInfoReturnable<Boolean> cir) {
        if (Pipelines.pending() && !reload.done().isCompletedExceptionally()) cir.setReturnValue(false);
    }
}
