package dev.voxlumen.mixin.sg;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.voxlumen.SeedGenVulkanite;
import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgMaterials;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = SgHeightApi.RENDERER, remap = false)
abstract class SgMeshMixin {
    // SGVK 0.1.0 writes FarFull, then derives FarHigh from the same matrix.
    // Leave the third read (CullViewProj) and the generator camera untouched.
    @ModifyExpressionValue(method = "mOmzFsaOjk", at = {
            @At(value = "INVOKE", ordinal = 0, target = "Lmobius/sgvulkanite/pecf44813/CjoUiwEvio$NblnKZCGxc;viewProjection()Lorg/joml/Matrix4fc;"),
            @At(value = "INVOKE", ordinal = 1, target = "Lmobius/sgvulkanite/pecf44813/CjoUiwEvio$NblnKZCGxc;viewProjection()Lorg/joml/Matrix4fc;")
    }, require = 0, expect = 2)
    private Matrix4fc vl$farProjection(Matrix4fc original) {
        return SeedGenVulkanite.farProjection(original);
    }

    // CameraFract.w is SGVK's 8-bit transition clock. Water already uses
    // the incoming tile exclusively. Make depth and material agree with it.
    @ModifyArg(method = "mOmzFsaOjk", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lcom/mojang/blaze3d/buffers/Std140Builder;putVec4(FFFF)Lcom/mojang/blaze3d/buffers/Std140Builder;"),
            index = 3, require = 0)
    private float vl$tileTransition(float clock) {
        return SgMaterials.transitionClock(clock);
    }

    // The direct model loop (four words per quad) binds the same arena
    // for consecutive runs. Each setUniform dirties the full descriptor set.
    // Keep the binding local to this list and preserve every indexed draw.
    @WrapWithCondition(method = "drawList(Lcom/mojang/renderpearl/api/commands/RenderPass;Ljava/util/List;"
            + "Lcom/mojang/renderpearl/api/buffers/GpuBuffer;[[II)V", require = 0,
            at = @At(value = "INVOKE", ordinal = 2, target = "Lcom/mojang/renderpearl/api/commands/RenderPass;"
                    + "setUniform(Ljava/lang/String;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;)V"))
    private boolean vl$bindQuads(RenderPass pass, String name, GpuBuffer buffer,
                                 @Local(argsOnly = true) int words, @Share("vl$quads") LocalRef<GpuBuffer> previous) {
        if (words != 4 || !"Quads".equals(name) || !SgMaterials.materialPass()) return true;
        if (buffer != null && buffer == previous.get()) return false;
        previous.set(buffer);
        return true;
    }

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
