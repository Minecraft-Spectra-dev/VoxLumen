package dev.voxlumen.mixin;

import net.minecraft.client.particle.DripParticle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Lava and obsidian tears share their sprite and particle class with water and honey. */
@Mixin(DripParticle.class)
public interface DripAccess {
    @Accessor("isGlowing") boolean vl$glowing();
}
