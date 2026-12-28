package dev.voxlumen.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.voxlumen.LevelBridge;
import dev.voxlumen.RendererPlugin;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.LightningBoltRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.*;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
abstract class LevelMixin implements LevelBridge {
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private OptionsRenderState optionsRenderState;
    @Shadow @Final private SectionOcclusionGraph sectionOcclusionGraph;
    @Shadow @Final private net.minecraft.gizmos.SimpleGizmoCollector renderThreadGizmos;
    @Shadow @Final private EntityRenderDispatcher entityRenderDispatcher;
    @Shadow private SectionRenderDispatcher sectionRenderDispatcher;
    @Shadow private ViewArea viewArea;
    @Shadow protected abstract void repositionCamera(CameraRenderState camera);
    @Shadow protected abstract void compileSections(CameraRenderState camera);
    @Shadow protected abstract void submitEntities(PoseStack pose, LevelRenderState state, SubmitNodeCollector output);
    @Shadow protected abstract void submitBlockEntities(PoseStack pose, LevelRenderState state, SubmitNodeCollector output);
    @Shadow protected abstract void submitTransientBlocks(PoseStack pose, SubmitNodeCollector output, LevelRenderState state);
    @Shadow public abstract boolean isSectionCompiledAndVisible(net.minecraft.core.BlockPos position, long duration);

    @Inject(method="scheduleTranslucentSectionResort", at=@At("HEAD"), cancellable=true)
    private void vl$skipSort(CallbackInfo ci) { ci.cancel(); }

    public void vl$updateSections() {
        // The skipped world pass normally consumes debug primitives every frame.
        // Retire them even though there is no raster debug overlay.
        renderThreadGizmos.drainGizmos();
        if (RendererPlugin.SODIUM_ACTIVE || viewArea == null || sectionRenderDispatcher == null) return;
        var state = levelRenderState;
        var camera = state.cameraRenderState;
        repositionCamera(camera);
        compileSections(camera);
        sectionOcclusionGraph.update(camera,optionsRenderState.fov,state.chunkLoadingRenderState);
    }

    public void vl$updateAndCollect(SubmitNodeStorage storage, SubmitNodeStorage self) {
        vl$updateSections();
        if (!RendererPlugin.SODIUM_ACTIVE && (viewArea == null || sectionRenderDispatcher == null)) return;
        var state = levelRenderState;
        var camera = state.cameraRenderState;
        if (state.playerCompiledSectionCallback != null &&
            isSectionCompiledAndVisible(camera.blockPos, Util.toMillis(optionsRenderState.chunkSectionFadeInTime)))
            state.playerCompiledSectionCallback.run();

        var poses = new PoseStack();
        var avatar = state.playerRenderState.avatarRenderState;
        boolean hasSelf = false;
        if (self != null && avatar != null) {
            for (var entity : state.entityRenderStates) {
                if (entity instanceof AvatarRenderState other && other.id == avatar.id) {
                    hasSelf = true;
                    break;
                }
            }
        }
        // Lightning has a separate world-space representation, including off-screen strikes.
        state.entityRenderStates.removeIf(entity->entity instanceof LightningBoltRenderState);
        submitEntities(poses,state,storage);
        if (self != null && !hasSelf && avatar != null) {
            var pos = camera.pos;
            entityRenderDispatcher.submit(avatar,camera,
                    avatar.x - pos.x(), avatar.y - pos.y(), avatar.z - pos.z(),
                    poses,self);
        }
        submitBlockEntities(poses,state,storage);
        submitTransientBlocks(poses,storage,state);
        state.particlesRenderState.submit(storage,camera);
        state.entityRenderStates.clear();
        state.blockEntityRenderStates.clear();
    }
}
