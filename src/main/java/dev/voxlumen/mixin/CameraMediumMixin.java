package dev.voxlumen.mixin;

import dev.voxlumen.CameraMedium;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(CameraRenderState.class)
abstract class CameraMediumMixin implements CameraMedium.Link {
    @Unique private CameraMedium vl$medium=CameraMedium.AIR;
    public CameraMedium vl$medium() { return vl$medium; }
    public void vl$setMedium(CameraMedium medium) { vl$medium=medium; }
}
