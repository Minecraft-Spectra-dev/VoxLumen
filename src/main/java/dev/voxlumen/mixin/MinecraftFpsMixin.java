package dev.voxlumen.mixin;

import com.mojang.blaze3d.platform.FramerateLimitTracker;
import dev.voxlumen.Config;
import dev.voxlumen.FrameGen;
import dev.voxlumen.Reflex;
import net.minecraft.client.FramerateLimiter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Integrates NVIDIA Reflex (VK_NV_low_latency2) frame pacing/markers and includes genuinely
 * presented generated frames in Minecraft's F3 / HUD FPS counter.
 */
@Mixin(Minecraft.class)
abstract class MinecraftFpsMixin {
    @Shadow private int frames;
    @Shadow @Final private FramerateLimitTracker framerateLimitTracker;
    @Shadow public ClientLevel level;

    @Inject(method = "runTick", at = @At("HEAD"))
    private void vl$reflexFrameStart(boolean renderLevel, CallbackInfo ci) {
        int limit = framerateLimitTracker != null ? framerateLimitTracker.getFramerateLimit() : 260;
        int mult = level != null ? FrameGen.activeOutputMultiplier() : 1;
        Reflex.onFrameStart(Config.current().reflex(), limit, mult);
    }

    @Inject(method = "renderFrame", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;render()V"))
    private void vl$reflexRenderStart(boolean renderLevel, CallbackInfo ci) {
        Reflex.onSimulationEndAndRenderStart();
    }

    @Inject(method = "renderFrame", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V",
            shift = At.Shift.AFTER))
    private void vl$reflexRenderEnd(boolean renderLevel, CallbackInfo ci) {
        Reflex.onRenderSubmitEnd();
    }

    @Redirect(method = "renderFrame", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/FramerateLimiter;limitDisplayFPS(I)V"))
    private void vl$reflexLimitFps(int framerateLimit) {
        if (!Reflex.handlesFrameLimit()) {
            FramerateLimiter.limitDisplayFPS(framerateLimit);
        }
    }

    @Inject(method = "renderFrame", at = @At(value = "FIELD",
            target = "Lnet/minecraft/client/Minecraft;frames:I",
            opcode = Opcodes.PUTFIELD, ordinal = 0, shift = At.Shift.AFTER))
    private void vl$countGeneratedFrames(boolean renderLevel, CallbackInfo ci) {
        int extra = FrameGen.consumeDisplayedGeneratedFrames();
        if (extra > 0) this.frames += extra;
    }
}
