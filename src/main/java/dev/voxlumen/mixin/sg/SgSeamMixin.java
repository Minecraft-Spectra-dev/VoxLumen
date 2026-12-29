package dev.voxlumen.mixin.sg;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgMaterials;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = SgHeightApi.SEAM, remap = false)
abstract class SgSeamMixin {
    // The first draw samples VanillaDepth (slot 4). Keep the pass clear
    // and the following geometry that seals visible vanilla chunk boxes.
    @WrapWithCondition(method = "run", require = 0, at = @At(value = "INVOKE", ordinal = 0,
            target = "Lcom/mojang/renderpearl/api/commands/RenderPass;draw(IIII)V"))
    private boolean vl$vanillaDepth(RenderPass pass, int count, int instances, int first, int base,
                                    @Local(index = 4) GpuTextureView depth) {
        return !SgMaterials.skipVanillaSeam(depth);
    }
}
