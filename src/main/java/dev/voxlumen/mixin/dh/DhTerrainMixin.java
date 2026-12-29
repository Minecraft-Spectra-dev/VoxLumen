package dev.voxlumen.mixin.dh;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.voxlumen.DhMaterials;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.render.blaze.BlazeDhTerrainRenderer", remap = false)
abstract class DhTerrainMixin implements DhMaterials.TerrainControl {
    // Once setPipeline is reached the pass is already open and GPU copies are illegal.
    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void vl$beforePass(@Coerce Object params, @Coerce Object pass, @Coerce Object buffers, CallbackInfo ci) {
        DhMaterials.beforePass(pass);
    }

    @WrapOperation(method = "render", require = 0, at = @At(value = "INVOKE",
            target = "Lcom/seibel/distanthorizons/common/render/blaze/wrappers/RenderPassWrapper;setPipeline(Lcom/mojang/blaze3d/pipeline/RenderPipeline;)V"))
    private void vl$terrain(@Coerce Object pass, RenderPipeline pipeline, Operation<Void> original, @Coerce Object params) {
        original.call(pass, DhMaterials.terrain(pass, pipeline, params));
    }
}
