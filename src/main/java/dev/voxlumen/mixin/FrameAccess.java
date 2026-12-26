package dev.voxlumen.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets="net.minecraft.client.renderer.texture.SpriteContents$FrameInfo")
public interface FrameAccess {
    @Accessor("index") int vl$index();
    @Accessor("time") int vl$time();
}
