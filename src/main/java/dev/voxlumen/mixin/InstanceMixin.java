package dev.voxlumen.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.Set;

@Mixin(VulkanInstance.class)
abstract class InstanceMixin {
    @Shadow @Final private Set<String> enabledExtensions;
    @Inject(method="getSupportedInstanceExtensions",at=@At("RETURN"))
    private void vl$ngx(CallbackInfoReturnable<Set<String>> cir) {
        String name="VK_KHR_get_physical_device_properties2";
        if (cir.getReturnValue().contains(name)) enabledExtensions.add(name);
    }
}
