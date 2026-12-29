package dev.voxlumen.mixin.sg;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.voxlumen.SgHeightApi;
import dev.voxlumen.SgMaterials;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = SgHeightApi.DETAIL, remap = false)
abstract class SgDetailMixin {
    @ModifyReturnValue(method = "scale(Lnet/minecraft/client/Minecraft;)D", at = @At("RETURN"), require = 0)
    private static double vl$materialScale(double scale) {
        return SgMaterials.detailScale(scale);
    }
}
