package dev.voxlumen.compat.sodium;

import dev.voxlumen.SodiumTerrain;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;

@Pseudo
@Mixin(targets="net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput",remap=false)
abstract class SodiumOutputMixin implements SodiumTerrain.Output {
    @Unique private SodiumTerrain.Snapshot vl$snapshot;

    @Override public void vl$setSnapshot(SodiumTerrain.Snapshot snapshot) { vl$snapshot=snapshot; }
    @Override public SodiumTerrain.Snapshot vl$snapshot() { return vl$snapshot; }
}
