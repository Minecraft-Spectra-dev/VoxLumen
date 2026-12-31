package dev.voxlumen.mixin;

import dev.voxlumen.IndigoCopy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = IndigoCopy.MESH + "MutableMeshImpl$1", remap = false)
abstract class IndigoEmitterMixin implements IndigoCopy.Holder {
    @Unique private IndigoCopy vl$copy;

    @Override public void vl$borrow(IndigoCopy copy) { vl$copy = copy; }

    @Inject(method = "emitDirectly", at = @At("HEAD"))
    private void vl$detach(CallbackInfo ci) {
        if (vl$copy != null) vl$copy.release(false);
    }
}
