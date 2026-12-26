package dev.voxlumen.mixin;

import com.mojang.blaze3d.vertex.MeshData;
import dev.voxlumen.Geometry;
import org.spongepowered.asm.mixin.*;

@Mixin(MeshData.class)
abstract class MeshMixin implements Geometry.LayerLink {
    @Unique private Geometry.Layer vl$layer;
    public Geometry.Layer vl$get() { return vl$layer; }
    public void vl$set(Geometry.Layer layer) { vl$layer = layer; }
}
