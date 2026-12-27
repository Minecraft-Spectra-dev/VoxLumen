package dev.voxlumen.mixin;

import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.voxlumen.FrameGenSurface;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.function.BooleanSupplier;

@Mixin(VulkanDevice.class)
abstract class SurfaceMixin {
    @Inject(method = "createSurface", at = @At("HEAD"), cancellable = true)
    private void vl$createSurface(long windowHandle, BooleanSupplier isIconified, boolean dxgi,
                                  CallbackInfoReturnable<GpuSurfaceBackend> cir) {
        if (System.getProperty("os.name", "").startsWith("Windows")) {
            cir.setReturnValue(new FrameGenSurface((VulkanDevice) (Object) this, windowHandle, isIconified));
        }
    }
}
