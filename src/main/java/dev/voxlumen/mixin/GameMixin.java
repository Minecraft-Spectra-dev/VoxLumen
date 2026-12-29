package dev.voxlumen.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.voxlumen.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class GameMixin {
    @Shadow @Final private Minecraft minecraft;
    @Shadow @Final private FogRenderer fogRenderer;
    @Shadow private boolean useUiLightmap;
    @Unique private PathRenderer vl$renderer;
    @Unique private boolean vl$unsupported;

    // Replace only world rendering. The normal render3dHud and GuiRenderer calls must survive.
    @Redirect(method="renderLevel",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Z)V"))
    private void vl$trace(LevelRenderer level, GraphicsResourceAllocator resources, boolean outline,
                          CameraRenderState camera, GpuBufferSlice fog, boolean depth) {
        String terrainFailure=RendererPlugin.SODIUM_ACTIVE ? SodiumTerrain.failure() : null;
        if (terrainFailure!=null) {
            if (!vl$unsupported) Unsupported.queue(minecraft,terrainFailure);
            vl$unsupported=true;
            vl$clearWorld();
            return;
        }
        if (vl$renderer == null) {
            String reason="请在视频设置中选择 Vulkan 并重启游戏。";
            if (!vl$unsupported && RenderSystem.getDevice() instanceof DeviceAccess front
                    && front.vl$backend() instanceof VulkanDevice device) {
                var caps=device.vkDevice().getCapabilities();
                if (!caps.VK_KHR_ray_query || !caps.VK_KHR_acceleration_structure) {
                    reason="Vulkan 已启用，当前设备未启用以下光追扩展。"
                            +(!caps.VK_KHR_ray_query ? "\nVK_KHR_ray_query" : "")
                            +(!caps.VK_KHR_acceleration_structure ? "\nVK_KHR_acceleration_structure" : "");
                } else {
                    if (!Pipelines.ready(device)) {
                        // Fallback for clients that bypass the normal startup overlay.
                        ((LevelBridge)level).vl$updateSections();
                        var status=Pipelines.status();
                        if (status!=null && minecraft.gui.screen()==null)
                            minecraft.gui.hud.setOverlayMessage(status,false);
                        vl$clearWorld();
                        return;
                    }
                    try { vl$renderer = new PathRenderer(device, Config.current()); }
                    catch (UnsupportedOperationException unsupported) {
                        reason="Vulkan 光追扩展已启用，设备能力检查未通过。\n"+unsupported.getMessage();
                        Config.LOG.error("VoxLumen capability check failed",unsupported);
                    }
                }
            }
            if (vl$renderer==null) {
                if (!vl$unsupported) {
                    vl$unsupported=true;
                    Unsupported.queue(minecraft,reason);
                }
                vl$clearWorld();
                return;
            }
        }
        RenderSystem.isRenderingLevel = true;
        try { vl$renderer.draw(minecraft,outline,fog); }
        finally { RenderSystem.isRenderingLevel = false; }
    }

    @Unique private void vl$clearWorld() {
        var target=((GameRenderer)(Object)this).mainRenderTarget();
        RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
                target.getColorTexture(),new org.joml.Vector4f(0,0,0,1),target.getDepthTexture(),0);
    }

    // The Vulkan device is ready here, before the initial resource reload
    // and any title screen, Quick Play or server connection.
    @Inject(method="<init>",at=@At("RETURN"))
    private void vl$prepareShaders(CallbackInfo ci) {
        if (!(RenderSystem.getDevice() instanceof DeviceAccess front)
                || !(front.vl$backend() instanceof VulkanDevice device)) return;
        var caps=device.vkDevice().getCapabilities();
        if (caps.VK_KHR_ray_query && caps.VK_KHR_acceleration_structure) Pipelines.start(device);
    }

    // The hand and its item already participate in the ray-query scene. Keep all other
    // 3D HUD work, including the original F3 axis crosshair and screen overlays.
    @Inject(method="renderItemInHand",at=@At("HEAD"),cancellable=true)
    private void vl$skipDuplicateHand(CallbackInfo ci) {
        RenderSystem.setShaderFog(fogRenderer.getBuffer(FogRenderer.FogMode.NONE));
        useUiLightmap=true;
        ci.cancel();
    }

    @Inject(method="render3dHud",at=@At("RETURN"))
    private void vl$endHud(CallbackInfo ci) { useUiLightmap=false; }

    @Redirect(method="render",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/Lightmap;render(Lnet/minecraft/client/renderer/state/LightmapRenderState;)V"))
    private void vl$noRasterLightmap(Lightmap owner, LightmapRenderState state) {
        if (DistantTerrain.INSTALLED) owner.render(state);
    }

    @Inject(method="applyPostEffects", at=@At("HEAD"), cancellable=true)
    private void vl$noScenePost(CallbackInfo ci) { ci.cancel(); }

    @Inject(method="render",at=@At("RETURN"))
    private void vl$levelExit(CallbackInfo ci) {
        var state = ((GameRenderer)(Object)this).gameRenderState();
        if (minecraft.level == null) vl$unsupported=false;
        if (!state.shouldRenderLevel && minecraft.level == null && vl$renderer != null) {
            vl$renderer.close();
            vl$renderer = null;
        }
    }

    @Inject(method="close",at=@At("HEAD"))
    private void vl$release(CallbackInfo ci) {
        if (vl$renderer != null) { vl$renderer.close(); vl$renderer = null; }
        Pipelines.shutdown();
    }
}
