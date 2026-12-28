package dev.voxlumen.mixin;

import dev.voxlumen.CameraMedium;
import dev.voxlumen.Config;
import dev.voxlumen.RendererPlugin;
import dev.voxlumen.WaterContacts;
import dev.voxlumen.WaterBoundary;
import dev.voxlumen.Weather;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.block.IceBlock;
import net.minecraft.world.level.dimension.DimensionType.Skybox;
import net.minecraft.world.level.material.FogType;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.BitSet;

/** Keep a small neighborhood behind the camera for occlusion, reflection and indirect rays. */
@Mixin(LevelExtractor.class)
abstract class ExtractorMixin {
    @Shadow @Final private LevelRenderer levelRenderer;
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow private ClientLevel level;
    @Unique private final BitSet vl$visibleIds = new BitSet();

    // Vanilla only extracts sky when its raster SkyRenderer has been allocated.
    @Inject(method="extract", at=@At("RETURN"))
    private void vl$sky(DeltaTracker delta, Camera camera, float partial, CallbackInfo ci) {
        if (level == null) return;
        var water=Config.current().water();
        ((WaterContacts.Source)level).vl$contacts().camera(water.enabled() && water.interactionStrength()>0 && water.speed()>0 ? camera.position():null);
        var eye=levelRenderState.cameraRenderState;
        var block=level.getBlockState(eye.blockPos).getBlock();
        var medium=block instanceof IceBlock ? CameraMedium.ICE
                : WaterBoundary.glassBlock(block) ? CameraMedium.GLASS
                : eye.fogType==FogType.WATER ? CameraMedium.WATER : CameraMedium.AIR;
        ((CameraMedium.Link)eye).vl$setMedium(medium);
        var options=Minecraft.getInstance().options;
        ((Weather.Link)eye).vl$weather().extract(level,eye.pos,partial,options.hideLightningFlash().get(),
                options.getEffectiveRenderDistance());
        var sky = levelRenderState.skyRenderState;
        sky.skybox = level.dimensionType().skybox();
        sky.skyColor = null;
        sky.rainBrightness = 0;
        if (sky.skybox != Skybox.NONE && sky.skybox != Skybox.END) {
            var probe = camera.attributeProbe();
            sky.sunAngle = (float)Math.toRadians(probe.getValue(EnvironmentAttributes.SUN_ANGLE,partial));
            sky.skyColor = probe.getValue(EnvironmentAttributes.SKY_COLOR,partial);
            sky.rainBrightness = 1-level.getRainLevel(partial);
        }
    }
    @Inject(method="applyFrustum",at=@At("RETURN"))
    private void vl$surround(Frustum frustum, CallbackInfo ci) {
        if (RendererPlugin.SODIUM_ACTIVE) return;
        var area = levelRenderer.viewArea();
        if (area == null) return;
        var camera = area.getCameraSectionPos();
        var visible = levelRenderer.visibleSections();
        vl$visibleIds.clear();
        for (var section:visible) vl$visibleIds.set(section.index);
        int r = Math.min(area.getViewDistance(),2);
        for (int y=-1;y<=1;y++) for (int z=-r;z<=r;z++) for (int x=-r;x<=r;x++) {
            var node = SectionPos.asLong(camera.x()+x, camera.y()+y, camera.z()+z);
            var section = area.getSections().getValue(node);
            if (section != null && section.getSectionNode() == node && !vl$visibleIds.get(section.index)) {
                visible.add(section);
                vl$visibleIds.set(section.index);
            }
        }
    }
}
