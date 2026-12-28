package dev.voxlumen.compat.sodium;

import dev.voxlumen.SodiumTerrain;
import java.util.List;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets="net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager",remap=false)
abstract class SodiumManagerMixin {
    @Unique private SodiumTerrain.Session vl$terrain;

    @Inject(method="<init>",at=@At("RETURN"))
    private void vl$start(CallbackInfo ci) { vl$terrain=SodiumTerrain.open(); }

    @Inject(method="updateWithResult",at=@At("RETURN"))
    private void vl$publish(@Coerce Object viewport,@Coerce Object section,@Coerce Object output,
                            List<?> updates,CallbackInfoReturnable<Integer> cir) {
        vl$terrain.accept(section,output);
    }

    @Inject(method="onSectionRemoved(III)V",at=@At("RETURN"))
    private void vl$remove(int x,int y,int z,CallbackInfo ci) {
        vl$terrain.unload(SectionPos.asLong(x,y,z));
    }

    @Inject(method="destroy()V",at=@At("HEAD"))
    private void vl$stop(CallbackInfo ci) { vl$terrain.close(); }
}
