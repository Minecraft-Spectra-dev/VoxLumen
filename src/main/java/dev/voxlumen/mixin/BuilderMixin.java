package dev.voxlumen.mixin;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import dev.voxlumen.Geometry;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.ArrayList;

@Mixin(SectionBufferBuilder.class)
abstract class BuilderMixin {
    @Shadow @Final private ArrayList<BakedQuad> bakedQuads;
    @Shadow @Final private ChunkSectionLayer layer;

    @Inject(method="build", at=@At("RETURN"))
    private void vl$capture(CallbackInfoReturnable<MeshData> cir) {
        MeshData data = cir.getReturnValue();
        if (data == null) return;
        try {
            ((Geometry.LayerLink)data).vl$set(Geometry.read(data.vertexBuffer(),
                data.drawState().vertexCount()/4, layer, bakedQuads));
        } catch (RuntimeException e) {
            dev.voxlumen.Config.LOG.error("VoxLumen failed to capture {} geometry",layer,e);
            throw e;
        }
    }
}
