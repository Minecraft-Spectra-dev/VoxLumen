package dev.voxlumen.mixin;

import dev.voxlumen.Pipelines;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Explain the wait for the shader compiler below the vanilla progress. */
@Mixin(LevelLoadingScreen.class)
abstract class LoadingScreenMixin extends Screen {
    protected LoadingScreenMixin(Component title) { super(title); }
    // A replacement for the startup overlay can bypass its completion
    // callback. Only defer automatic entry, never an explicit disconnect.
    @Inject(method="tick",at=@At(value="INVOKE",
            target="Lnet/minecraft/client/gui/screens/LevelLoadingScreen;onClose()V"),cancellable=true)
    private void vl$waitForShaders(CallbackInfo ci) {
        if (Pipelines.pending()) ci.cancel();
    }

    @Inject(method="extractRenderState",at=@At("RETURN"))
    private void vl$shaderProgress(GuiGraphicsExtractor graphics,CallbackInfo ci) {
        var status=Pipelines.status();
        if (status!=null) graphics.centeredText(font,status,width/2,height-24,-1);
    }
}
