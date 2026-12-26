package dev.voxlumen.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import java.util.List;

@Mixin(targets="net.minecraft.client.renderer.texture.SpriteContents$AnimatedTexture")
public interface AnimationAccess {
    @Accessor("frames") List<?> vl$frames();
    @Accessor("frameRowSize") int vl$columns();
    @Accessor("interpolateFrames") boolean vl$interpolate();
}
