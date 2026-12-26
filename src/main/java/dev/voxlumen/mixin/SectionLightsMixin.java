package dev.voxlumen.mixin;

import com.mojang.blaze3d.vertex.VertexSorting;
import dev.voxlumen.BlockLights;
import dev.voxlumen.WaterBoundary;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SectionCompiler.class)
abstract class SectionLightsMixin {
    @Inject(method="compile",at=@At("RETURN"))
    private void vl$lights(SectionPos pos, RenderSectionRegion region, VertexSorting sorting,
                           SectionBufferBuilderPack pack, CallbackInfoReturnable<SectionCompiler.Results> cir) {
        var results=cir.getReturnValue();
        ((BlockLights.Link)(Object)results).vl$setLights(BlockLights.capture(pos,region,results));
        WaterBoundary.bind(pos,region,results);
    }
}
