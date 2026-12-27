package dev.voxlumen.mixin;

import dev.voxlumen.BlockLights;
import dev.voxlumen.Geometry;
import dev.voxlumen.LeafFaces;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import java.util.List;

@Mixin(SectionCompiler.Results.class)
abstract class ResultLightsMixin implements BlockLights.Link {
    @Unique private List<Geometry.Light> vl$lights=List.of();
    @Unique private LeafFaces vl$leaves;
    public LeafFaces vl$leaves() { return vl$leaves; }
    public void vl$setLeaves(LeafFaces value) { vl$leaves=value; }
    public void vl$setLights(List<Geometry.Light> value) { vl$lights=value; }
    public List<Geometry.Light> vl$lights() { return vl$lights; }
}
