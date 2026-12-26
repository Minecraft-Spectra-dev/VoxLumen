package dev.voxlumen.mixin;

import dev.voxlumen.Geometry;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import java.util.List;

/** Keep the compiled section when invisible emitters are its only contents. */
@Mixin(targets="net.minecraft.client.renderer.chunk.SectionRenderDispatcher$RenderSection$CompileTask")
abstract class LightOnlyMixin {
    @Unique private boolean vl$hasLight;
    @ModifyVariable(method="doTask",at=@At("STORE"),ordinal=0)
    private CompiledSectionMesh vl$inspect(CompiledSectionMesh mesh) {
        var terrain=((Geometry.SectionLink)mesh).vl$terrain();
        vl$hasLight=terrain!=null && !terrain.lights().isEmpty();
        return mesh;
    }
    @Redirect(method="doTask",at=@At(value="INVOKE",target="Ljava/util/List;isEmpty()Z"))
    private boolean vl$empty(List<?> entities) { return !vl$hasLight && entities.isEmpty(); }
}
