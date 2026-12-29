package dev.voxlumen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4fStack;

import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Exercise the public SGVK pass contract without starting its generator or a GPU. */
final class SeedGenVulkaniteChecks {
    private static final String HALF = "sgvulkanite:pipeline/lod_half_composite";
    private static final GpuTextureView MAIN = new View(), EMPTY = new View(), OTHER = new View();
    private static final List<GpuTextureView> OUTPUTS = List.of(MAIN);

    private static final class View implements GpuTextureView {
        public boolean isClosed() { return false; }
        public GpuTexture texture() { throw new AssertionError("No GPU resources during binding checks"); }
        public int baseMipLevel() { return 0; }
        public int mipLevels() { return 1; }
        public int getWidth(int level) { return 16; }
        public int getHeight(int level) { return 16; }
        public void close() {}
    }

    private static GpuTextureView sample() {
        return SeedGenVulkanite.sampledDepth(HALF, "MainDepth", MAIN, OUTPUTS);
    }

    public static final class Host {
        static final LevelRenderState state = new LevelRenderState();
        static final GpuBufferSlice fog = new GpuBufferSlice(null, 0, 16);
        static final Matrix4fStack stack = new Matrix4fStack(2);
        static boolean active, other, fail;
        static final StringBuilder events = new StringBuilder();

        public static void viewIn() { events.append("in "); }
        public static void viewOut() {
            if (sample() != MAIN) throw new AssertionError("SGVK depth binding survived drawLods");
            events.append("out");
        }
        public static org.joml.Matrix4fc renderProjection() { return state.cameraRenderState.projectionMatrix; }
        public static boolean otherLevel() { return other; }
        public static boolean drawsLods() { return active; }
        public static void drawLods(LevelRenderState level, GpuBufferSlice slice) {
            if (level != state || slice != fog || stack.m30() != 5f) throw new AssertionError("SGVK camera or fog");
            if (sample() != (active ? EMPTY : MAIN)
                    || SeedGenVulkanite.sampledDepth("voxlumen:sgvulkanite/pipeline/lod_half_composite_plain",
                            "MainDepth", MAIN, OUTPUTS) != (active ? EMPTY : MAIN)
                    || SeedGenVulkanite.sampledDepth("other", "MainDepth", MAIN, OUTPUTS) != MAIN
                    || SeedGenVulkanite.sampledDepth(HALF, "LodDepth", MAIN, OUTPUTS) != MAIN
                    || SeedGenVulkanite.sampledDepth(HALF, "MainDepth", MAIN, List.of(OTHER)) != MAIN
                    || SeedGenVulkanite.sampledDepth(HALF, "MainDepth", OTHER, List.of(OTHER)) != OTHER)
                throw new AssertionError("SGVK depth substitution affected an unrelated binding");
            if (active && CompletableFuture.supplyAsync(SeedGenVulkaniteChecks::sample).join() != MAIN)
                throw new AssertionError("SGVK depth binding escaped the render thread");
            events.append("draw ");
            RenderSystem.setShaderFog(slice);
            if (fail) throw new IllegalStateException("simulated failure");
        }
    }

    static void run() throws ReflectiveOperationException {
        float distance = DistantTerrain.nearRange(128, 98);
        if (distance < Math.hypot(128, 98) || distance > 182
                || DistantTerrain.nearRange(128, 143) < Math.hypot(128, 143)
                || DistantTerrain.nearRange(128, 263000) != 128)
            throw new AssertionError("LOD transition range");
        var header = ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        header.putInt(Frame.EFFECTS, Frame.VANILLA_WATER);
        // Same camera near plane, different far planes for Border and Let it Rip.
        var border = new DistantTerrain.Layer(null, null, 0, 1.1110085e-9f, .05f, DistantTerrain.SG_COLOR);
        border.write(header, 63);
        float z = header.getFloat(Frame.DISTANT + 4) / (2.5829638e-6f + header.getFloat(Frame.DISTANT));
        if (Math.abs(z - 19349) > 2) throw new AssertionError("Border depth");
        var infinite = new DistantTerrain.Layer(null, null, 0, 3.1044008e-11f, .05f, DistantTerrain.SG_TRANSLUCENT);
        infinite.write(header, 63);
        z = header.getFloat(Frame.DISTANT + 4) / (1.6099654e-7f + header.getFloat(Frame.DISTANT));
        if (Math.abs(z - 310506) > 2 || header.getFloat(Frame.DISTANT + 8) != 63
                || header.getInt(Frame.DISTANT + 12) != DistantTerrain.SG_TRANSLUCENT
                || header.getInt(Frame.EFFECTS) != (Frame.VANILLA_WATER | DistantTerrain.ENABLED))
            throw new AssertionError("Lost reversed-Z projection at extreme LOD distances");
        var api = new SeedGenVulkanite.Api(Host.class);
        Host.state.cameraRenderState.viewRotationMatrix.translation(2f, 0f, 0f);
        Host.stack.translation(3f, 0f, 0f);
        Host.active = Host.other = Host.fail = false;
        check(api, false, "in draw out");
        Host.active = true;
        check(api, true, "in clear draw out");
        Host.other = true;
        check(api, false, "in out");
        Host.other = false;
        Host.fail = true;
        check(api, false, "in clear draw out");
    }

    private static void check(SeedGenVulkanite.Api api, boolean expected, String events)
            throws ReflectiveOperationException {
        Host.events.setLength(0);
        var fog = RenderSystem.getShaderFog();
        try {
            boolean drawn = api.draw(Host.state, Host.fog, Host.stack, () -> {
                Host.events.append("clear ");
                return new SeedGenVulkanite.Depth(MAIN, EMPTY);
            });
            if (Host.fail || drawn != expected) throw new AssertionError("SGVK layer availability");
        } catch (InvocationTargetException e) {
            if (!Host.fail || !(e.getCause() instanceof IllegalStateException)) throw e;
        }
        if (!events.contentEquals(Host.events) || Host.stack.m30() != 3f || RenderSystem.getShaderFog() != fog)
            throw new AssertionError("SGVK view lifecycle " + Host.events);
    }
}
