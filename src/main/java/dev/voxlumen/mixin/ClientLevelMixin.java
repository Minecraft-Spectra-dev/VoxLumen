package dev.voxlumen.mixin;

import dev.voxlumen.WaterContacts;
import dev.voxlumen.Lightning;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class ClientLevelMixin implements WaterContacts.Source, Lightning.Source {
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
