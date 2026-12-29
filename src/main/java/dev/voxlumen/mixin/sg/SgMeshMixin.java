package dev.voxlumen.mixin.sg;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgMaterials;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = SgHeightApi.RENDERER, remap = false)
abstract class SgMeshMixin {
    // The experimental water and model mesh programs bypass PipelineBuilder.
    // Pick their regular draw paths locally. The ID-only terrain mesh uses
    // on() without arguments and still feeds the normal material resolve.
    @ModifyExpressionValue(method = "draw", at = @At(value = "INVOKE",
            target = "Lmobius/sgvulkanite/p177fe45e/CJSEWFCbNc;on(I)Z"), require = 0)
    private boolean vl$meshShading(boolean enabled) {
        return SgMaterials.meshShading(enabled);
    }

    @Inject(method = "draw", at = @At("HEAD"), require = 0)
    private void vl$beginDraw(CallbackInfo ci) {
        SgMaterials.deferOpaque();
    }

    // In SGVK 0.1.0 the first three uses open solid passes. The fourth
    // reopens the main target for water, after all opaque model draws.
    @Inject(method = "draw", at = @At(value = "INVOKE", ordinal = 3,
            target = "Lmobius/sgvulkanite/pecf44813/CjoUiwEvio;mEBaFUatOI("
                    + "Lcom/mojang/renderpearl/api/commands/CommandEncoder;Lcom/mojang/blaze3d/pipeline/RenderTarget;"
                    + "Lcom/mojang/renderpearl/api/buffers/GpuBuffer;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)"
                    + "Lcom/mojang/renderpearl/api/commands/RenderPass;"), require = 0)
    private void vl$beforeWater(CallbackInfo ci) {
        SgMaterials.beforeWater();
    }
}
