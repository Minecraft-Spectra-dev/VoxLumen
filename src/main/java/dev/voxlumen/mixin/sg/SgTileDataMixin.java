package dev.voxlumen.mixin.sg;

import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgHeightTiles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = SgHeightApi.MESH, remap = false)
abstract class SgTileDataMixin implements SgHeightTiles.Mesh {
    @Shadow public abstract long key();
    @Shadow public abstract int[] opaque();
    @Shadow public abstract int[] translucent();
    @Shadow public abstract int[] faceCounts();
    @Shadow public abstract int packY();

    @Inject(method = "isEmpty()Z", at = @At("RETURN"), require = 0)
    private void vl$note(CallbackInfoReturnable<Boolean> ci) {
        SgHeightTiles.note(this, ci.getReturnValueZ());
    }
}
