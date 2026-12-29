package dev.voxlumen.mixin.sg;

import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgHeightTiles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = SgHeightApi.RUN, remap = false)
abstract class SgRunMixin implements SgHeightTiles.Run {}
