package dev.voxlumen.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.feature.FlameFeatureRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(FlameFeatureRenderer.class)
public interface FlameAccess {
    @Invoker("prepare")
    void vl$flame(FlameFeatureRenderer.Submit submit, VertexConsumer out,
                  TextureAtlasSprite first, TextureAtlasSprite second);
}
