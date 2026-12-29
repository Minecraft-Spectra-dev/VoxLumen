package dev.voxlumen.mixin.dh;

import dev.voxlumen.DhMaterials;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeDhFogRenderer", remap = false)
abstract class DhFogMixin implements DhMaterials.FogControl {
    @Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$skipFog(CallbackInfo ci) {
        if (DhMaterials.skipFog()) ci.cancel();
    }
}
