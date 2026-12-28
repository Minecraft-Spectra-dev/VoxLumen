package dev.voxlumen.mixin;

import dev.voxlumen.AtlasTransfers;
import dev.voxlumen.BlockSpriteIndex;
import dev.voxlumen.LabPbr;
import net.minecraft.client.renderer.texture.*;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.List;

@Mixin(TextureAtlas.class)
abstract class AtlasMixin {
    @Shadow private List<TextureAtlasSprite> sprites;
    @Shadow private TextureResources texture;
    @Shadow @Final private Identifier location;
    @Unique private AtlasTransfers vl$transfer;
    @Unique private BlockSpriteIndex vl$blockSprites;
    @Unique private LabPbr.Atlas vl$materials;

    @Unique private boolean vl$worldAtlas() {
        return switch (location.getPath()) {
            case "textures/atlas/blocks.png", "textures/atlas/particles.png", "textures/atlas/items.png" -> true;
            default -> false;
        };
    }
    @Redirect(method="upload",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;isAnimated()Z"))
    private boolean vl$noScratchTextures(TextureAtlasSprite sprite) {
        return !vl$worldAtlas() && sprite.isAnimated();
    }
    @Inject(method="uploadInitialContents",at=@At("HEAD"),cancellable=true)
    private void vl$transferSprites(CallbackInfo ci) {
        if (!vl$worldAtlas()) return;
        vl$transfer=new AtlasTransfers(texture.texture(),sprites);
        if (!location.getPath().equals("textures/atlas/particles.png"))
            vl$materials=LabPbr.publish(location,texture.texture(),sprites);
        if (location.getPath().equals("textures/atlas/blocks.png"))
            vl$blockSprites=BlockSpriteIndex.publish(sprites);
        ci.cancel();
    }
    @Inject(method="cycleAnimationFrames",at=@At("HEAD"),cancellable=true)
    private void vl$animate(CallbackInfo ci) {
        if (vl$materials!=null) vl$materials.tick();
        if (vl$transfer!=null) { vl$transfer.tick(); ci.cancel(); }
    }
    @Inject(method="clearTextureData",at=@At("HEAD"))
    private void vl$release(CallbackInfo ci) {
        if (vl$materials!=null) { vl$materials.retire(); vl$materials=null; }
        if (vl$blockSprites!=null) { vl$blockSprites.retire(); vl$blockSprites=null; }
        if (vl$transfer!=null) { vl$transfer.close(); vl$transfer=null; }
    }
}
