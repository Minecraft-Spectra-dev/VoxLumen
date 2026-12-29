package dev.voxlumen.mixin.sg;

import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgHeightTiles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.concurrent.Executor;

@Pseudo
@Mixin(targets = SgHeightApi.RENDERER, remap = false)
abstract class SgArenaMixin {
    // Keep SGVK's supplier and future, including its failure and close paths.
    @ModifyArg(method = "mcmQFKTBbE()V", require = 1, index = 1,
            at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;"
                    + "supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private Executor vl$spareArena(Executor original) {
        return SgHeightTiles.arenaExecutor(this, original);
    }
}
