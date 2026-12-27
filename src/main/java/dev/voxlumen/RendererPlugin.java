package dev.voxlumen;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import java.util.List;
import java.util.Set;

/** Decide before installing any Vulkan, terrain, presentation or HUD hooks. Sodium
 * replaces the vanilla section dispatcher and view area that feed our ray scene. */
public final class RendererPlugin implements IMixinConfigPlugin {
    public static final boolean SODIUM = FabricLoader.getInstance().isModLoaded("sodium");

    static boolean enabled(String mixin, boolean sodium) {
        return !sodium || "dev.voxlumen.mixin.SodiumNoticeMixin".equals(mixin);
    }

    @Override public boolean shouldApplyMixin(String target, String mixin) {
        return enabled(mixin, SODIUM);
    }

    @Override public void onLoad(String pkg) {
        if (SODIUM) LoggerFactory.getLogger("VoxLumen").warn(
                "Sodium replaces the terrain renderer. VoxLumen ray tracing is disabled for this session.");
    }
    @Override public List<String> getMixins() { return List.of(); }
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public void preApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
    @Override public void postApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
}
