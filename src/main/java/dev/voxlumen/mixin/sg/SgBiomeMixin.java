package dev.voxlumen.mixin.sg;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgMaterials;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Arrays;

@Pseudo
@Mixin(targets = SgHeightApi.BIOMES, remap = false)
abstract class SgBiomeMixin {
    @Shadow @Final private byte[] ftOzjJvITJ;
    @Unique private volatile byte[] vl$tintModes;

    // Both entry points already hold SGVK's palette monitor. Publish only
    // resolved position-dependence flags, never colors or the upload version.
    @Inject(method = "colorsAfter([J)[I", at = @At("HEAD"), require = 1)
    private void vl$publishTintModes(CallbackInfoReturnable<int[]> ci) {
        if (!SgMaterials.materialPass()) vl$tintModes = null;
        else if (!Arrays.equals(vl$tintModes, ftOzjJvITJ)) vl$tintModes = ftOzjJvITJ.clone();
    }

    // IDs are append-only. Live tint refresh is the only operation that
    // reclassifies a resolved ID. Drop the snapshot before it starts.
    @Inject(method = "mmfCFhDcRD()I", at = @At("HEAD"), require = 1)
    private void vl$refreshTints(CallbackInfoReturnable<Integer> ci) {
        vl$tintModes = null;
    }

    // SGVK asks this for every generated column. Unknown IDs and failed
    // probes still use the original synchronized path. A varying biome
    // still evaluates its actual position and registers the resulting tint.
    @WrapOperation(method = "mDsXQtAmZS(Lnet/minecraft/core/Holder;III)I", require = 1,
            at = @At(value = "INVOKE", target = "Lmobius/sgvulkanite/p450d8cfc/CjEChPMJyI;mlLmQIvDjM(I)Z"))
    private boolean vl$positionTint(@Coerce Object palette, int id, Operation<Boolean> original) {
        byte[] modes = vl$tintModes;
        if (modes != null && id > 0 && id < modes.length && modes[id] != 0) return modes[id] == 2;
        return original.call(palette, id);
    }
}
