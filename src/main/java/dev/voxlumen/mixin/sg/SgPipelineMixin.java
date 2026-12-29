package dev.voxlumen.mixin.sg;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.PipelineBuilder;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import dev.voxlumen.SgMaterials;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PipelineBuilder.class)
abstract class SgPipelineMixin {
    @Inject(method = "compilePipeline(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout$Subpass;Lcom/mojang/blaze3d/pipeline/ShaderSource;)Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline$Pending;",
            at = @At("HEAD"))
    private void vl$remember(RenderPipeline pipeline, RenderPassLayout.Subpass subpass, ShaderSource source,
                             CallbackInfoReturnable<CompiledRenderPipeline.Pending> ci) {
        SgMaterials.remember(pipeline);
    }

    @WrapOperation(method = "generateBackendCreateInfo", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/pipeline/PipelineBuilder;loadShaderSource(Lnet/minecraft/resources/Identifier;Lcom/mojang/renderpearl/api/pipeline/ShaderType;Lcom/mojang/blaze3d/pipeline/ShaderSource;)Ljava/lang/String;"))
    private String vl$materialSource(Identifier id, ShaderType type, ShaderSource source,
                                     Operation<String> original, RenderPipeline pipeline) {
        return SgMaterials.shader(pipeline, type, original.call(id, type, source));
    }
}
