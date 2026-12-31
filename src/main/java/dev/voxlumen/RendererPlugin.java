package dev.voxlumen;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Select the terrain source before installing Vulkan, presentation or HUD hooks. */
public final class RendererPlugin implements IMixinConfigPlugin {
    private static final FabricLoader LOADER = FabricLoader.getInstance();
    public static final boolean SODIUM = LOADER.isModLoaded("sodium");
    public static final boolean SODIUM_ACTIVE = LOADER.getModContainer("sodium")
            .filter(mod -> supportsSodium(mod.getMetadata().getVersion().getFriendlyString(),
                    LOADER.isModLoaded("iris"), path -> mod.findPath(path).isPresent())).isPresent();

    // Probe resources without loading mixin targets. Iris can replace the compact vertex format.
    static boolean supportsSodium(String version, boolean iris, Predicate<String> present) {
        if (iris || !"0.9.4+mc26.4".equals(version)) return false;
        String chunk = "net/caffeinemc/mods/sodium/client/render/chunk/";
        return present.test(chunk + "RenderSectionManager.class")
                && present.test(chunk + "compile/ChunkBuildOutput.class")
                && present.test(chunk + "compile/tasks/ChunkBuilderMeshingTask.class")
                && present.test(chunk + "vertex/format/impl/CompactChunkVertex.class");
    }

    static boolean enabled(String mixin, boolean sodium, boolean active) {
        if (mixin.startsWith("dev.voxlumen.compat.sodium.")) return active;
        return !sodium || active || "dev.voxlumen.mixin.SodiumNoticeMixin".equals(mixin);
    }

    @Override public boolean shouldApplyMixin(String target, String mixin) {
        return enabled(mixin, SODIUM, SODIUM_ACTIVE);
    }

    private boolean mainConfig;

    @Override public void onLoad(String pkg) {
        mainConfig = pkg.equals("dev.voxlumen.mixin");
        if (!SODIUM || !mainConfig) return;
        var log = LoggerFactory.getLogger("VoxLumen");
        if (SODIUM_ACTIVE) log.info("Using Sodium terrain meshes for ray tracing");
        else log.warn("Ray tracing disabled. VoxLumen requires Sodium 0.9.4+mc26.4 without Iris, or vanilla terrain.");
    }
    @Override public List<String> getMixins() {
        if (!mainConfig || (SODIUM && !SODIUM_ACTIVE)) return List.of();
        var mixins = new ArrayList<String>();
        if (!SODIUM_ACTIVE && LOADER.getModContainer("fabric-renderer-indigo")
                .filter(mod -> mod.getMetadata().getVersion().getFriendlyString().equals("10.0.6+d014d2f6ed"))
                .isPresent()) {
            mixins.add("IndigoMeshMixin");
            mixins.add("IndigoEditMixin");
            mixins.add("IndigoEmitterMixin");
        }
        if (SODIUM_ACTIVE && LOADER.isModLoaded("sgvulkanite")) {
            mixins.add("VulkaniteDepthMixin");
            mixins.add("sg.SgPipelineMixin");
            mixins.add("sg.SgPassMixin");
            LOADER.getModContainer("sgvulkanite").filter(SgHeightApi::supports).ifPresent(mod -> {
                mixins.add("sg.SgTileDataMixin");
                mixins.add("sg.SgMeshMixin");
                mixins.add("sg.SgTileLifeMixin");
                if (SgHeightApi.knownArenas(mod)) mixins.add("sg.SgArenaMixin");
                if (SgHeightApi.knownBiomes(mod)) mixins.add("sg.SgBiomeMixin");
                if (SgHeightApi.knownSeam(mod)) mixins.add("sg.SgSeamMixin");
                if (SgHeightApi.hasFaceAtlas(mod)) {
                    mixins.add("sg.SgAtlasMixin");
                    mixins.add("sg.SgRunMixin");
                    mixins.add("sg.SgDrawMixin");
                }
                if (System.getProperty("sgvulkanite.detailheight") == null
                        && System.getProperty("sgvulkanite.detailppd") == null
                        && mod.findPath(SgHeightApi.DETAIL.replace('.', '/') + ".class").isPresent()) {
                    mixins.add("sg.SgDetailMixin");
                    if (SgHeightApi.hasProjectedWidth(mod)) mixins.add("sg.SgFootprintMixin");
                }
            });
        }
        if (LOADER.getModContainer("distanthorizons")
                .filter(mod -> "3.5.0".equals(mod.getMetadata().getVersion().getFriendlyString())).isPresent()) {
            mixins.add("dh.DhTerrainMixin");
            mixins.add("dh.DhFogMixin");
            mixins.add("dh.DhHeightMixin");
        }
        return mixins;
    }
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public void preApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
    @Override public void postApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
}
