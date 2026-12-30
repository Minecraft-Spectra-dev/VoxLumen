package dev.voxlumen.mixin;

import dev.voxlumen.SkyOcclusion;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunk.class)
abstract class SkySourcesMixin implements SkyOcclusion.Source {
    // ScalableLux removes the vanilla sky source map. Keep a private map only
    // for chunks visited by the cave pass, without changing the light engine.
    @Unique private ChunkSkyLightSources vl$sky;

    @Override public ChunkSkyLightSources vl$skySources() {
        if (vl$sky == null) {
            var chunk = (LevelChunk)(Object)this;
            var sources = new ChunkSkyLightSources(chunk);
            sources.fillFrom(chunk);
            vl$sky = sources;
        }
        return vl$sky;
    }

    @Inject(method = "setBlockState", at = @At("RETURN"))
    private void vl$updateSky(BlockPos pos, BlockState state, int flags, CallbackInfoReturnable<BlockState> ci) {
        if (vl$sky == null) return;
        var before = ci.getReturnValue();
        if (before != null && LightEngine.hasDifferentLightProperties(before, state))
            vl$sky.update((LevelChunk)(Object)this, pos.getX() & 15, pos.getY(), pos.getZ() & 15);
    }

    @Inject(method = "replaceWithPacketData", at = @At("HEAD"))
    private void vl$replaceSky(CallbackInfo ci) {
        vl$sky = null;
    }
}
