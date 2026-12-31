package dev.voxlumen.mixin;

import dev.voxlumen.IndigoCopy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = IndigoCopy.MESH + "MutableMeshImpl", remap = false)
abstract class IndigoEditMixin implements IndigoCopy.Holder {
    @Unique private IndigoCopy vl$copy;

    @Override public void vl$borrow(IndigoCopy copy) { vl$copy = copy; }

    @Inject(method = "immutableCopy", at = @At("HEAD"), cancellable = true)
    private void vl$snapshot(CallbackInfoReturnable<Object> ci) {
        if (vl$copy != null) ci.setReturnValue(vl$copy.source());
    }

    @Inject(method = "forEachMutable", at = @At("HEAD"))
    private void vl$edit(CallbackInfo ci) {
        if (vl$copy != null) vl$copy.release(false);
    }

    @Inject(method = "clear", at = @At("HEAD"))
    private void vl$clear(CallbackInfo ci) {
        if (vl$copy != null) vl$copy.release(true);
    }
}
