package dev.voxlumen.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.voxlumen.Features;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.Set;

@Mixin(VulkanFeatureSets.class)
abstract class FeaturesMixin {
    @Inject(method="optionalFeatureSets", at=@At("RETURN"))
    private static void vl$enable(CallbackInfoReturnable<Set<FeatureSet>> cir) {
        var sets = cir.getReturnValue();
        sets.add(Features.rayQueries());
        sets.add(Features.pipelineCacheControl());
        sets.add(Features.nrd());
        sets.add(Features.dlss());
        sets.add(Features.dlssFg());
        sets.add(Features.reflex());
        sets.add(Features.fsr());
        sets.add(Features.fsr4());
    }
}
