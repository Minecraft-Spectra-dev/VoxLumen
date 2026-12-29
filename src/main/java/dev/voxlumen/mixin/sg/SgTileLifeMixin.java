package dev.voxlumen.mixin.sg;

import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgHeightTiles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = SgHeightApi.RENDERER, remap = false)
abstract class SgTileLifeMixin {
    @Unique private SgHeightTiles vl$heights;
    @Shadow public abstract boolean packedOpaque();

    @Inject(method = "syncTables(Lmobius/sgvulkanite/p2a783ffa/CvKDNxALvq;Lmobius/sgvulkanite/p450d8cfc/CjEChPMJyI;"
            + "Lmobius/sgvulkanite/p2a783ffa/CoMrYhAuEr;)V", at = @At("HEAD"), require = 0)
    private void vl$models(@Coerce Object models, @Coerce Object biomes, @Coerce Object atlas, CallbackInfo ci) {
        var observer = SgHeightTiles.models(this, models, biomes, atlas);
        if (observer != null) vl$heights = observer;
    }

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
