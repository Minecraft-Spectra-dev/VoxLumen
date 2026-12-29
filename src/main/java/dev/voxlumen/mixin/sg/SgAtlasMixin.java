package dev.voxlumen.mixin.sg;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.voxlumen.SgFaceColors;
import dev.voxlumen.SgHeightApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.ref.WeakReference;
import java.util.Arrays;

@Pseudo
@Mixin(targets = SgHeightApi.ATLAS, remap = false)
abstract class SgAtlasMixin implements SgFaceColors.Atlas {
    // Multiple SGVK views can share the same atlas, including views created before our first draw.
    @Unique private final long[] vl$averages = new long[15872];
    @Unique private WeakReference<Object> vl$source;
    @Unique private int vl$slot = -1;

    @Override public long[] vl$faceColors() { return vl$averages; }

    @Inject(method = SgHeightApi.UPLOAD, at = @At("HEAD"), require = 0)
    private void vl$begin(@Coerce Object source, int budget, CallbackInfoReturnable<Integer> ci) {
        if (vl$source != null && vl$source.refersTo(source)) return;
        if (vl$source != null) Arrays.fill(vl$averages, 0);
        vl$source = new WeakReference<>(source);
    }

    @ModifyExpressionValue(method = SgHeightApi.STAGE, require = 0,
            at = @At(value = "INVOKE", target = SgHeightApi.SLOT, ordinal = 0))
    private int vl$nextTile(int slot) {
        vl$slot = slot;
        return slot;
    }

    @ModifyExpressionValue(method = SgHeightApi.STAGE, require = 0, at = @At(value = "INVOKE",
            target = "Lmobius/sgvulkanite/pecf44813/FaceAtlas;" + SgHeightApi.MIPS))
    private int[][][] vl$sample(int[][][] chain) {
        SgFaceColors.capture(vl$averages, vl$slot, chain);
        vl$slot = -1;
        return chain;
    }
}
