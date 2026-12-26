package dev.voxlumen.mixin;

import dev.voxlumen.CameraMedium;
import dev.voxlumen.Weather;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(CameraRenderState.class)
abstract class CameraMediumMixin implements CameraMedium.Link, Weather.Link {
    @Unique private final Weather vl$weather=new Weather();
    public Weather vl$weather() { return vl$weather; }
    @Unique private CameraMedium vl$medium=CameraMedium.AIR;
    public CameraMedium vl$medium() { return vl$medium; }
    public void vl$setMedium(CameraMedium medium) { vl$medium=medium; }
}
