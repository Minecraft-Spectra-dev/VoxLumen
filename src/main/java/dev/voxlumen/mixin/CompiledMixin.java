package dev.voxlumen.mixin;

import dev.voxlumen.Geometry;
import dev.voxlumen.BlockLights;
import net.minecraft.client.renderer.chunk.*;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CompiledSectionMesh.class)
abstract class CompiledMixin implements Geometry.SectionLink {
    @Unique private Geometry.Terrain vl$mesh, vl$culled;
    @Inject(method="<init>",at=@At("RETURN"))
    private void vl$attach(TranslucencyPointOfView view, SectionCompiler.Results result, long time, CallbackInfo ci) {
        vl$mesh = new Geometry.Terrain(vl$layer(result,ChunkSectionLayer.SOLID),
            vl$layer(result,ChunkSectionLayer.CUTOUT),vl$layer(result,ChunkSectionLayer.TRANSLUCENT),
            ((BlockLights.Link)(Object)result).vl$lights());
        var leaves=((BlockLights.Link)(Object)result).vl$leaves();
        vl$culled=leaves==null?vl$mesh:leaves.cull(vl$mesh);
    }
    @Unique private static Geometry.Layer vl$layer(SectionCompiler.Results r, ChunkSectionLayer l) {
        var mesh = r.renderedLayers.get(l);
        return mesh == null ? null : ((Geometry.LayerLink)mesh).vl$get();
    }
    public Geometry.Terrain vl$terrain(boolean leafCulling) { return leafCulling?vl$culled:vl$mesh; }
}
