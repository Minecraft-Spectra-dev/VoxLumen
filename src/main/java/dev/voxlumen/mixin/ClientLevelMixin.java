package dev.voxlumen.mixin;

import dev.voxlumen.WaterContacts;
import dev.voxlumen.Lightning;
import dev.voxlumen.RainImpacts;
import dev.voxlumen.PuddleMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class ClientLevelMixin implements WaterContacts.Source, Lightning.Source, RainImpacts.Source, PuddleMap.Source {
    @Unique private final PuddleMap vl$puddles=new PuddleMap();
    @Override public PuddleMap vl$puddles() {return vl$puddles;}

    // Also called when the server replaces only the biome data.
    @Inject(method="onChunkLoaded",at=@At("RETURN"))
    private void vl$rainChanged(ChunkPos pos,CallbackInfo ci) {vl$puddles.invalidate(pos.x(),pos.z());}

    @Inject(method="unload",at=@At("HEAD"))
    private void vl$forgetRain(LevelChunk chunk,CallbackInfo ci) {
        var pos=chunk.getPos();
        vl$puddles.invalidate(pos.x(),pos.z());
    }

    @Unique private final RainImpacts vl$impacts=new RainImpacts();
    @Override public RainImpacts vl$rainImpacts() {return vl$impacts;}

    @Inject(method="tickWeatherEffects",at=@At("HEAD"))
    private void vl$ageDrops(CallbackInfo ci) {vl$impacts.advance();}

    // Keep vanilla sound selection, particle preferences and smoke on hot blocks.
    // Only replace this call site's opaque blue rain sprites.
    @Redirect(method="tickWeatherEffects",at=@At(value="INVOKE",
            target="Lnet/minecraft/client/multiplayer/ClientLevel;addParticle(Lnet/minecraft/core/particles/ParticleOptions;DDDDDD)V"))
    private void vl$splash(ClientLevel level,ParticleOptions particle,double x,double y,double z,
                           double vx,double vy,double vz) {
        if(particle==ParticleTypes.RAIN)vl$impacts.drop(x,y,z);
        else level.addParticle(particle,x,y,z,vx,vy,vz);
    }

    @Unique private final Lightning.Tracker vl$lightning=new Lightning.Tracker();
    @Override public Lightning.Tracker vl$lightning() {return vl$lightning;}
    @Inject(method="addEntity",at=@At("RETURN"))
    private void vl$strike(Entity e,CallbackInfo ci) {
        if(e instanceof LightningBolt bolt && ((ClientLevel)(Object)this).getEntity(e.getId())==e)
            vl$lightning.add(bolt);
    }
    @Unique private final WaterContacts vl$water=new WaterContacts();
    @Unique private Vec3 vl$beforeTick;
    @Override public WaterContacts vl$contacts() {return vl$water;}

    @Inject(method="tickEntities",at=@At("HEAD"))
    private void vl$beginContacts(CallbackInfo ci) {vl$water.begin((ClientLevel)(Object)this);}

    @Inject(method="tickNonPassenger",at=@At("HEAD"))
    private void vl$previousPosition(Entity entity,CallbackInfo ci) {vl$beforeTick=entity.position();}

    @Inject(method="tickNonPassenger",at=@At(value="INVOKE",target="Lnet/minecraft/world/entity/Entity;tick()V",shift=At.Shift.AFTER))
    private void vl$contact(Entity entity,CallbackInfo ci) {
        if(!(entity instanceof net.minecraft.world.entity.player.Player))vl$water.moved(entity,vl$beforeTick);
    }

    @Inject(method="tickEntities",at=@At("RETURN"))
    private void vl$publishContacts(CallbackInfo ci) {vl$water.publish();}
}
