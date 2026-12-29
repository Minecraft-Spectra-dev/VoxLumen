package dev.voxlumen.mixin.sg;

import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgHeightTiles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = SgHeightApi.RENDERER, remap = false)
abstract class SgTileLifeMixin {
    @Unique private SgHeightTiles vl$heights;
    @Shadow public abstract boolean packedOpaque();

    @Inject(method = "putBiomes(J[B)V", at = @At("HEAD"), require = 0)
    private void vl$upload(long key, byte[] biomes, CallbackInfo ci) {
        var observer = SgHeightTiles.upload(this, key, packedOpaque());
        if (observer != null) vl$heights = observer;
        else if (vl$heights != null) vl$heights.remove(this, key);
    }

    @Inject(method = "removeBiomes(J)V", at = @At("HEAD"), require = 0)
    private void vl$drop(long key, CallbackInfo ci) {
        if (vl$heights != null) vl$heights.remove(this, key);
    }

    @Inject(method = "close()V", at = @At("HEAD"), require = 0)
    private void vl$release(CallbackInfo ci) {
        if (vl$heights != null) vl$heights.release(this);
        vl$heights = null;
    }
}
