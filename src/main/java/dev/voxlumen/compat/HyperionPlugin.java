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
        if (RendererPlugin.SODIUM) return List.of();
        return FabricLoader.getInstance().getModContainer("hyperion")
                .flatMap(mod -> mod.findPath("dev/hyperion/client/VoxPanel.class")).isPresent()
                ? List.of("HyperionPanelMixin") : List.of();
    }

    @Override public boolean shouldApplyMixin(String target, String mixin) {
        return "dev.hyperion.client.VoxPanel".equals(target);
    }

    @Override public void onLoad(String pkg) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public void preApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
    @Override public void postApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
}
