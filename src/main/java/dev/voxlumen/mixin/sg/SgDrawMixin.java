package dev.voxlumen.mixin.sg;

import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgHeightTiles;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Pseudo
@Mixin(targets = SgHeightApi.RENDERER, remap = false)
abstract class SgDrawMixin {
    @Shadow @Final public static Object GHOST;

    @Inject(method = SgHeightApi.MASKS, at = @At("HEAD"), require = 0)
    private void vl$masks(Long2IntMap masks, Long2IntMap fades, CallbackInfo ci) {
        SgHeightTiles.masks(this, masks);
    }

    @Inject(method = SgHeightApi.DRAW, at = @At("HEAD"), require = 0)
    private void vl$draw(@Coerce Object state, List<?> opaque, List<?> under, List<?> top,
                         @Coerce Object fog, long version, CallbackInfo ci) {
        SgHeightTiles.visible(this, opaque, version, GHOST);
    }
}
