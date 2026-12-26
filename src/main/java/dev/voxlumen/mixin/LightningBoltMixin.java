package dev.voxlumen.mixin;

import dev.voxlumen.Lightning;
import net.minecraft.world.entity.LightningBolt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(LightningBolt.class)
abstract class LightningBoltMixin implements Lightning.Pulse {
    @Shadow private int life;
    public int vl$life() {return life;}
}
