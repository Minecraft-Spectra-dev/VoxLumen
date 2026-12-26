package dev.voxlumen.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxlumen.AtlasTransfers;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SpriteContents.class)
abstract class SpriteMixin implements AtlasTransfers.Source {
    @Shadow private NativeImage[] byMipLevel;
    @Unique private AtlasTransfers.Sequence vl$sequence;
    @Inject(method="createAnimatedTexture",at=@At("RETURN"))
    private void vl$read(CallbackInfoReturnable<?> cir) {
        if (cir.getReturnValue() instanceof AnimationAccess sequence)
            vl$sequence=AtlasTransfers.Sequence.from(sequence);
    }
    public NativeImage[] vl$images() { return byMipLevel; }
    public AtlasTransfers.Sequence vl$sequence() { return vl$sequence; }
}
