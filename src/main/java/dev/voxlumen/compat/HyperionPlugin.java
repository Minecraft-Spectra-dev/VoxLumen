package dev.voxlumen.compat;

import dev.voxlumen.RendererPlugin;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import java.util.List;
import java.util.Set;

/** Do not ask Mixin to resolve a third-party class on a loader-only installation. */
public final class HyperionPlugin implements IMixinConfigPlugin {
    @Override public List<String> getMixins() {
        if (RendererPlugin.SODIUM && !RendererPlugin.SODIUM_ACTIVE) return List.of();
        var host = FabricLoader.getInstance().getModContainer("hyperion");
        if (host.isEmpty() || host.get().findPath("dev/hyperion/client/VoxPanel.class").isEmpty()) return List.of();
        return host.get().findPath("dev/hyperion/client/VoxPresets.class").isPresent()
                ? List.of("HyperionPanelMixin", "HyperionPresetsMixin") : List.of("HyperionPanelMixin");
    }

    @Override public boolean shouldApplyMixin(String target, String mixin) {
        return "dev.hyperion.client.VoxPanel".equals(target) || "dev.hyperion.client.VoxPresets".equals(target);
    }

    @Override public void onLoad(String pkg) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public void preApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
    @Override public void postApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
}
