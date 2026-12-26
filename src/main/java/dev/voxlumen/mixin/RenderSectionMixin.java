package dev.voxlumen.mixin;

import net.minecraft.client.renderer.chunk.*;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.nio.ByteBuffer;

/** Publish the compiler result under the same lock, without allocating vanilla terrain buffers. */
@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionMixin {
    @Shadow @Final private SectionRenderDispatcher this$0;
    @Shadow protected abstract void checkSectionMesh(CompiledSectionMesh mesh);

    @Inject(method="addSectionBuffersToUberBuffer", at=@At("HEAD"), cancellable=true)
    private void vl$publish(ChunkSectionLayer layer, CompiledSectionMesh mesh, ByteBuffer vertices,
                            ByteBuffer indices, CallbackInfoReturnable<Boolean> cir) {
        if (vertices != null) {
            this$0.lock();
            try {
                mesh.setIndexBufferUploaded(layer);
                mesh.setVertexBufferUploaded(layer);
                checkSectionMesh(mesh);
            } finally { this$0.unlock(); }
        }
        cir.setReturnValue(true);
    }
}
