package dev.voxlumen.mixin.sg;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgMaterials;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = SgHeightApi.TILES, remap = false)
abstract class SgFootprintMixin {
    @Unique private boolean vl$materialWalk;

    // SGVK copies the view after joining the previous walk and before
    // submitting the next one. Its worker cannot read our render ThreadLocal.
    @Inject(method = SgHeightApi.WALK, at = @At(value = "INVOKE", ordinal = 0,
            target = "Lorg/joml/Matrix4f;set(Lorg/joml/Matrix4fc;)Lorg/joml/Matrix4f;"), require = 0)
    private void vl$beginWalk(CallbackInfo ci) {
        vl$materialWalk = SgMaterials.materialPass();
    }

    // The material pass already selects the incoming surface. Keep the
    // parent coverage mask for missing children, but skip the duplicate
    // draws and mask updates for the discarded side of the fade.
    @ModifyReturnValue(method = "mbyYlZVsCh(J)Z", at = @At("RETURN"), require = 0)
    private boolean vl$fadeActive(boolean active) {
        return active && !vl$materialWalk;
    }

    @ModifyExpressionValue(method = "mnSnLffRMr(J)V", require = 0, at = @At(value = "FIELD",
            target = "Lmobius/sgvulkanite/p450d8cfc/CQMcOxGiDU;fERcdLeGrD:Z"))
    private boolean vl$keepOldMesh(boolean enabled) {
        return enabled && !vl$materialWalk;
    }

    // SGVK tests visibility with a 0.8x projection. Use that same margin
    // when clipping the projected box. Clipping to the smaller display can
    // otherwise give a ready tile zero area just before a turn reveals it.
    @ModifyConstant(method = SgHeightApi.SIZE, require = 0, expect = 4,
            slice = @Slice(from = @At(value = "FIELD", ordinal = 2,
                    target = "Lmobius/sgvulkanite/p450d8cfc/CQMcOxGiDU;fGqbybLGrY:Z"),
                    to = @At(value = "INVOKE", target = "Ljava/lang/Math;sqrt(D)D")),
            constant = {@Constant(doubleValue = -1.), @Constant(doubleValue = 1.)})
    private double vl$projectionBound(double bound) {
        return vl$materialWalk ? bound * 1.25 : bound;
    }

    // This branch already accounts for curvature, zoom and screen clipping.
    @ModifyExpressionValue(method = SgHeightApi.SIZE, require = 0,
            slice = @Slice(from = @At(value = "INVOKE", target = "Ljava/lang/Math;sqrt(D)D")),
            at = @At(value = "INVOKE", target = "Ljava/lang/Math;min(DD)D", ordinal = 0))
    private double vl$cellSize(double original, @Local(index = SgHeightApi.PROJECTED_WIDTH) double width) {
        return vl$materialWalk ? SgMaterials.cellFootprint(original, width) : original;
    }
}
