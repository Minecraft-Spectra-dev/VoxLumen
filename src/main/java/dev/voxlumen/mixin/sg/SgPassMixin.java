package dev.voxlumen.mixin.sg;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import dev.voxlumen.SgMaterials;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(FrontendRenderPass.class)
abstract class SgPassMixin {
    @ModifyVariable(method = "setPipeline", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private CompiledRenderPipeline vl$surface(CompiledRenderPipeline original) {
        return SgMaterials.select(original);
    }
}
