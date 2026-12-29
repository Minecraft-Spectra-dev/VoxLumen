package dev.voxlumen;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4f;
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
        static final Matrix4f cached = new Matrix4f().rotateZ(.02f);
        static final Matrix4f raster = new Matrix4f().m20(-.001f).m21(.002f).m23(-1).m32(.05f).m33(0);
        static boolean active, other, fail, uncached, upload, uploaded;
        static final StringBuilder events = new StringBuilder();

        public static void viewIn() { events.append("in "); }
        public static void viewOut() {
            if (sample() != MAIN || SeedGenVulkanite.consumeClear(MAIN))
                throw new AssertionError("SGVK depth binding survived drawLods");
            events.append("out");
        }
        public static org.joml.Matrix4fc renderProjection() { return uncached ? null : cached; }
        public static void setRenderProjection(Matrix4f projection) {
            if (uncached) throw new AssertionError("SGVK cache enabled during a fallback frame");
            cached.set(projection);
        }
        public static boolean otherLevel() { return other; }
        public static boolean drawsLods() { return active; }
        public static void drawLods(LevelRenderState level, GpuBufferSlice slice) {
            if (level != state || slice != fog || stack.m30() != 5f) throw new AssertionError("SGVK camera or fog");
            if (raster.equals(uncached ? level.cameraRenderState.projectionMatrix : cached) != (active && !uploaded))
                throw new AssertionError("SGVK projection did not follow the LOD pass");
            if (upload) {
                var expected = new Matrix4f(raster).mul(level.cameraRenderState.viewRotationMatrix);
                if (!expected.equals(SeedGenVulkanite.farProjection(cached)))
                    throw new AssertionError("SGVK far projection differs from raster projection");
                uploaded = true;
            }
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
            if (SeedGenVulkanite.consumeClear(OTHER) || SeedGenVulkanite.consumeClear(MAIN) != active
                    || SeedGenVulkanite.consumeClear(MAIN))
                throw new AssertionError("Only the first seam pass may rely on the matching depth clear");
            events.append("draw ");
            RenderSystem.setShaderFog(slice);
            if (fail) throw new IllegalStateException("simulated failure");
        }
    }

    static void run() throws ReflectiveOperationException {
        checkJitter();
        checkFootprint();
        checkMeshBounds();
        checkScaledPrimary();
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
        Host.uncached = true;
        check(api, false, "in clear draw out");
        Host.fail = false;
        check(api, true, "in clear draw out");
        Host.uncached = false;
        Host.upload = true;
        check(api, true, "in clear draw out");
        check(api, true, "in clear draw out");
        if (SeedGenVulkanite.farProjection(Host.cached) != Host.cached)
            throw new AssertionError("SGVK matrix upload escaped its pass");
        Host.upload = Host.uploaded = false;
    }

    private static void checkJitter() {
        for (var mode : Reconstruction.values()) {
            for (int width : new int[]{1920, 1919}) {
                int input = mode.estimate(width, 1080).width();
                for (int f = 0; f < mode.phases; f++) {
                    for (int base = 2; base <= 3; base++) {
                        float jitter = mode.jitter(f, base);
                        float shift = DistantTerrain.rasterShift(jitter, input, width);
                        if (Math.abs(shift * width) > .50001f || (mode == Reconstruction.NATIVE && shift != 0))
                            throw new AssertionError("LOD raster offset outside pixel");
                        double uv = (input / 2 + .5 + jitter) / input;
                        for (int size : new int[]{width, (width + 1) / 2}) {
                            int c = (int) ((uv + shift) * size);
                            double point = (c + .5) / size - shift;
                            double error = Math.abs(point - uv) * size;
                            if (error > (size == width && width % input == 0 ? 1e-5 : .50001)
                                    || (int) ((point + shift) * size) != c)
                                throw new AssertionError("LOD sample mismatch " + mode + " at " + size);
                        }
                    }
                }
            }
        }
    }

    private static void checkMeshBounds() {
        if (DistantMesh.innerRadius(0, 0, 341, 192, 2, 1, 128) != 0)
            throw new AssertionError("Unknown depth extent must keep every ray");
        // Cover both halves of an odd cell. A coarser depth image can
        // move a corner farther from its centre than the nominal spacing.
        for (int w : new int[]{161, 960, 1919, 1920}) {
            int h = w * 9 / 16;
            float radius = DistantMesh.innerRadius(w, h, 341, 192, 2, 1, 128);
            if (!(radius > 0 && radius < 128)) throw new AssertionError("Empty LOD interior");
            double dx = 0, dy = 0;
            for (int x = 0; x < 341; x++)
                dx = Math.max(dx, 4.0 * Math.ceilDiv((x + 1) * w / 341 - x * w / 341, 2) / w);
            for (int y = 0; y < 192; y++)
                dy = Math.max(dy, 2.0 * Math.ceilDiv((y + 1) * h / 192 - y * h / 192, 2) / h);
            double span = 24.0 / 192;
            if (radius > 128 * (1 - span - (1 + span) * Math.hypot(dx, dy)))
                throw new AssertionError("LOD bounds would cull a valid corner");
        }
    }

    private static void checkScaledPrimary() {
        var view = ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        int lod = DistantTerrain.ENABLED | DistantTerrain.RAY_MESH;
        int source = 2 | 1 << 8;
        view.putInt(Frame.DIMENSIONS, 2560).putInt(Frame.DIMENSIONS + 4, 1440)
                .putInt(Frame.DIMENSIONS + 8, 3840).putInt(Frame.DIMENSIONS + 12, 2160);
        view.putFloat(92, 1).putInt(Frame.EFFECTS, lod).putInt(Frame.FLAGS_OFFSET, source)
                .putInt(Frame.PATH_DEPTH_OFFSET, 2).putFloat(Frame.SHADOW_OFFSET + 12, 1)
                .putFloat(Frame.SKY_OFFSET + 12, 1).putInt(Frame.WATER_OFFSET, WaterPass.LOCAL)
                .putFloat(Frame.VIEW_BYTES - 4, 16).putInt(Frame.VIEW_BYTES - 8, 1);
        var tiles = new NativeTiles();
        for (int i = 0; i < 5; i++) {
            tiles.plan(view.putFloat(176, dev.voxlumen.View.halton(i + 1, 2) - .5f), Integer.MAX_VALUE);
            if (view.getInt(Frame.FLAGS_OFFSET) != (source | NativeTiles.AIR_PRIMARY | NativeTiles.SHORE))
                throw new AssertionError("Jittered LOD must retrace each pixel and light the shore");
        }
        tiles.plan(view.putInt(Frame.WATER_OFFSET, WaterPass.LOCAL | WaterPass.BOATS), Integer.MAX_VALUE);
        if (view.getInt(Frame.FLAGS_OFFSET) != (source | NativeTiles.AIR_PRIMARY | NativeTiles.SHORE))
            throw new AssertionError("Boats must not send the entire ocean through the full shader");
        view.putInt(Frame.WATER_OFFSET, WaterPass.LOCAL);
        tiles.plan(view.putFloat(Frame.VIEW_BYTES - 4, 0).putInt(Frame.VIEW_BYTES - 8, 0), Integer.MAX_VALUE);
        if (view.getInt(Frame.FLAGS_OFFSET) != (source | NativeTiles.AIR_PRIMARY | NativeTiles.SHORE))
            throw new AssertionError("SR open water must use the input queue");
        tiles.plan(view.putInt(Frame.WATER_OFFSET, WaterPass.LOCAL | WaterPass.BOATS), Integer.MAX_VALUE);
        if (view.getInt(Frame.FLAGS_OFFSET) != (source | NativeTiles.AIR_PRIMARY | NativeTiles.SHORE))
            throw new AssertionError("SR boat clipping must also work with no lights");
        tiles.plan(view.putInt(Frame.WATER_OFFSET, WaterPass.BOATS), Integer.MAX_VALUE);
        if (view.getInt(Frame.FLAGS_OFFSET) != (source | NativeTiles.AIR_PRIMARY))
            throw new AssertionError("Boat clipping alone has no water field");
        view.putInt(Frame.WATER_OFFSET, WaterPass.LOCAL);
        int rr = source | dev.voxlumen.View.RR_MODE_BIT;
        for (int i = 0; i < 5; i++) {
            tiles.plan(view.putInt(Frame.FLAGS_OFFSET, rr), Integer.MAX_VALUE);
            if (view.getInt(Frame.FLAGS_OFFSET) != (rr | NativeTiles.AIR_PRIMARY | NativeTiles.SHORE))
                throw new AssertionError("RR must refresh every LOD input without native reuse");
        }
        for (int mode : new int[]{rr, source}) {
            view.putInt(Frame.FLAGS_OFFSET, mode);
            for (int field : new int[]{WaterPass.WIND, WaterPass.WAKES}) {
                tiles.plan(view.putInt(Frame.WATER_OFFSET, field), Integer.MAX_VALUE);
                if (view.getInt(Frame.FLAGS_OFFSET) != (mode | NativeTiles.AIR_PRIMARY | NativeTiles.SHORE))
                    throw new AssertionError("Distant water must not require a sheet below the camera");
            }
            view.putInt(Frame.WATER_OFFSET, WaterPass.LOCAL);
            tiles.plan(view.putInt(Frame.EFFECTS, 0), Integer.MAX_VALUE);
            if (view.getInt(Frame.FLAGS_OFFSET) != (mode | NativeTiles.AIR_PRIMARY | NativeTiles.SHORE))
                throw new AssertionError("Turning off LOD must not disable per-pixel primary routing");
            view.putInt(Frame.EFFECTS, lod);
            for (int[] change : new int[][]{{92, 0}, {Frame.EFFECTS, lod | Frame.NO_ADAPTIVE},
                    {Frame.EFFECTS, DistantTerrain.ENABLED}, {Frame.PATH_DEPTH_OFFSET, 1}}) {
                int old = view.getInt(change[0]);
                tiles.plan(view.putInt(change[0], change[1]), Integer.MAX_VALUE);
                if (view.getInt(Frame.FLAGS_OFFSET) != mode)
                    throw new AssertionError("Invalid reconstruction queue after transition at " + change[0]);
                view.putInt(change[0], old);
            }
            tiles.plan(view, 16 * 2560 * 1440 + 16);
            if (view.getInt(Frame.FLAGS_OFFSET) != mode) throw new AssertionError("Undersized input queue");
        }
    }

    private static void checkFootprint() {
        // A 128-block coastal tile spans 232 pixels near the left edge of
        // a 99 degree view, despite a radial estimate below 2 px per cell.
        double focal = 540 / Math.tan(Math.toRadians(99 * .5));
        double radial = 4 * focal / 1126;
        double edge = SgMaterials.cellFootprint(radial, 232);
        if (radial >= 2 || edge <= 2 || edge > radial * 2)
            throw new AssertionError("SGVK wide-angle tile footprint");
        if (SgMaterials.cellFootprint(radial, radial * 64) != radial
                || SgMaterials.cellFootprint(radial, 0) != radial
                || SgMaterials.cellFootprint(0, 1920) != 0
                || SgMaterials.cellFootprint(radial, 1920) <= edge
                || SgMaterials.cellFootprint(radial, 1920) >= radial * 2)
            throw new AssertionError("SGVK central, clipped or extreme tile");
        if (SgMaterials.materialPass()) throw new AssertionError("SGVK material selection outside draw");
        try (var ignored = SgMaterials.begin(null, null, new DistantOpaque(), true)) {
            if (!SgMaterials.materialPass()) throw new AssertionError("SGVK material walk");
            try (var fallback = SgMaterials.begin(null, null, new DistantOpaque(), false)) {
                if (SgMaterials.materialPass()) throw new AssertionError("SGVK fallback walk");
            }
        }
    }

    private static void check(SeedGenVulkanite.Api api, boolean expected, String events)
            throws ReflectiveOperationException {
        Host.events.setLength(0);
        var fog = RenderSystem.getShaderFog();
        var before = new Matrix4f(Host.cached);
        var camera = new Matrix4f(Host.state.cameraRenderState.projectionMatrix);
        try {
            boolean drawn = api.draw(Host.state, Host.fog, Host.stack, Host.raster, () -> {
                Host.events.append("clear ");
                return new SeedGenVulkanite.Depth(MAIN, EMPTY);
            });
            if (Host.fail || drawn != expected) throw new AssertionError("SGVK layer availability");
        } catch (InvocationTargetException e) {
            if (!Host.fail || !(e.getCause() instanceof IllegalStateException)) throw e;
        }
        if (!events.contentEquals(Host.events) || Host.stack.m30() != 3f || RenderSystem.getShaderFog() != fog
                || !before.equals(Host.cached) || !camera.equals(Host.state.cameraRenderState.projectionMatrix))
            throw new AssertionError("SGVK view lifecycle " + Host.events);
    }
}
