package dev.voxlumen.mixin;

import dev.voxlumen.Geometry;
import net.minecraft.client.particle.*;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Smoke, portals and many unrelated effects use the same generic sprites.
 * Preserve the kind before the client batches quads by atlas and layer. */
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
        if(self instanceof DripAccess drop)
            return drop.vl$glowing()?Geometry.particleLight(light,"glow"):light;
        // SimpleAnimatedParticle includes end rods, totems and the package-private
        // firework sparks. Ordinary squid ink is black and has no radiance.
        if(self instanceof SimpleAnimatedParticle || self instanceof FireworkParticles.OverlayParticle
                || self instanceof FireflyParticle || self instanceof GlowParticle || self instanceof PortalParticle
                || self instanceof EmissiveRisingParticle || self instanceof DragonBreathParticle
                || self instanceof SculkChargeParticle || self instanceof SculkChargePopParticle
                || self instanceof ShriekParticle || self instanceof VibrationSignalParticle
                || self instanceof TrialSpawnerDetectionParticle || self instanceof TrailParticle
                || self instanceof HugeExplosionParticle || self instanceof FlyStraightTowardsParticle)
            return Geometry.particleLight(light,"glow");
        if(self instanceof FlyTowardsPositionParticle) {
            String id=sprite.contents().name().getPath();
            if(id.startsWith("sga_") || id.equals("vault_connection"))
                return Geometry.particleLight(light,"glow");
        }
        return light;
    }
}
