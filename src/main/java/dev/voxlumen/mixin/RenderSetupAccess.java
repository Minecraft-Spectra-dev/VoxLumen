package dev.voxlumen.mixin;

import net.minecraft.client.renderer.rendertype.RenderSetup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import java.util.Map;

@Mixin(RenderSetup.class)
public interface RenderSetupAccess {
    @Accessor("textures") Map<String, ?> vl$textures();
    @Accessor("useOverlay") boolean vl$useOverlay();
}
