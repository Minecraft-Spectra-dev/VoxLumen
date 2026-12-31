package dev.voxlumen.mixin;

import dev.voxlumen.IndigoCopy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = IndigoCopy.MESH + "MeshViewImpl", remap = false)
abstract class IndigoMeshMixin {
    @Shadow int[] data;
    @Shadow int limit;

    @Inject(method = "outputTo", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$append(@Coerce Object emitter, CallbackInfo ci) {
        if (limit >= 4096 && IndigoCopy.append(this, data, limit, emitter)) ci.cancel();
    }
}
