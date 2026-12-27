package dev.voxlumen.mixin;

import dev.voxlumen.Geometry;
import net.minecraft.client.particle.*;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Smoke shares generic sprites with explosions, ash and many other effects.
 * Preserve its identity before the client batches quads by atlas and layer. */
@Mixin(SingleQuadParticle.class)
abstract class ParticleMixin {
    @Shadow protected TextureAtlasSprite sprite;

    @ModifyArg(method="extractRotatedQuad(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lorg/joml/Quaternionf;FFFF)V",
        at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;add(Lnet/minecraft/client/particle/SingleQuadParticle$Layer;FFFFFFFFFFFFII)V"),
        index=14)
    private int vl$particleKind(int light) {
        Object self=this;
        if(self instanceof SmokeParticle || self instanceof CampfireSmokeParticle)
            return Geometry.particleLight(light,"smoke");
        if(self instanceof FlameParticle || self instanceof LavaParticle)
            return Geometry.particleLight(light,sprite.contents().name().getPath());
        return light;
    }
}
