package dev.voxlumen.mixin;

import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import dev.voxlumen.SeedGenVulkanite;
import dev.voxlumen.SgMaterials;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(FrontendRenderPass.class)
abstract class VulkaniteDepthMixin {
    @Shadow private FrontendRenderPipeline boundPipeline;
    @Shadow @Final private List<GpuTextureView> attachmentTextureViews;

    // Keep RenderPearl's normal attachment validation on the resulting sample.
    @ModifyVariable(method = "setUniform(Ljava/lang/String;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;)V",
            at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private GpuTextureView vl$sampleDepth(GpuTextureView view, String name, GpuTextureView original, GpuSampler sampler) {
        if (sampler == null || boundPipeline == null
                || !("MainDepth".equals(name) || "SmallDepth".equals(name) || "LodSmall".equals(name))) return view;
        return SeedGenVulkanite.sampledDepth(boundPipeline.name(), name, view, attachmentTextureViews);
    }

    @Inject(method = "close", at = @At("RETURN"))
    private void vl$opaqueSurface(CallbackInfo ci) {
        if (boundPipeline != null) SgMaterials.finished(boundPipeline.name(), attachmentTextureViews);
    }
}
