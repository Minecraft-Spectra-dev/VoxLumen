package dev.voxlumen.mixin.dh;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.voxlumen.DhHeightTiles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;
import java.util.ArrayList;

/** Read while the CPU staging buffers are still owned by DH, before it queues uploads. */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer", remap = false)
abstract class DhHeightMixin {
    @Unique private DhHeightTiles.Section vl$heights;

    @WrapOperation(method = "tryMakeAndUploadBuffersAsync", require = 0, at = @At(value = "INVOKE", ordinal = 0,
            target = "Lcom/seibel/distanthorizons/core/dataObjects/render/bufferBuilding/LodBufferContainer;addBufferSizes(Ljava/util/ArrayList;)V"))
    private static void vl$stage(@Coerce Object container, ArrayList<ByteBuffer> buffers, Operation<Void> original,
                                 long pos, @Coerce Object level, ArrayList<ByteBuffer> solid, ArrayList<ByteBuffer> transparent,
                                 ArrayList<ByteBuffer> withoutSsao, @Coerce Object format) {
        original.call(container, buffers);
        ((DhHeightMixin) container).vl$heights = DhHeightTiles.capture(pos, level, format, solid, withoutSsao);
    }

    @Inject(method = "updateTotals(Z)V", at = @At("RETURN"), require = 0)
    private void vl$publish(boolean uploaded, CallbackInfo ci) {
        if (vl$heights != null) vl$heights.uploaded(uploaded);
    }
}
