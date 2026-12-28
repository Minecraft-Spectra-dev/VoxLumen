package dev.voxlumen.compat.sodium;

import dev.voxlumen.SodiumTerrain;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets="net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask",remap=false)
abstract class SodiumMeshingMixin {
    // Target the concrete return type, excluding the compiler-generated bridge.
    @Inject(method="execute(Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildContext;"+
            "Lnet/caffeinemc/mods/sodium/client/util/task/CancellationToken;)"+
            "Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildOutput;",at=@At("RETURN"))
    private void vl$capture(@Coerce Object context,@Coerce Object cancellation,CallbackInfoReturnable<Object> cir) {
        SodiumTerrain.capture(context,cir.getReturnValue());
    }
}
