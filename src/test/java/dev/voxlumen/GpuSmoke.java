package dev.voxlumen;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;
import java.nio.*;
import java.nio.file.Path;
import java.util.*;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.KHRSynchronization2.*;
import static org.lwjgl.vulkan.EXTDebugUtils.*;
import static dev.voxlumen.Gpu.check;

/** Explicit opt-in, off-screen Vulkan test. Never run by Gradle build or ordinary offline checks. */
public final class GpuSmoke {
    private static int errors;
    private static boolean progressive, tiles, shore, vanillaWater, quality, denoise, nrd, ice, lightning, storm, exposure, glare, dof;
    private static boolean restir, gi, giEdge, ao, stages, integrated;
    private static boolean grass, lamp, mirrors, pipelines, lighting, lod, weather, atmosphere, blockClouds, orbit, water, caustics, volumetric, heat, emission, portal, labPbr;
    private static Upscaler.Backend upscalerBackend = Upscaler.Backend.NATIVE;
    private static Reconstruction mode = Reconstruction.NATIVE;
    private static FrameGen.Backend fgBackend = FrameGen.Backend.OFF;
    private static int fgMultiplier = 2;
    private static boolean allPresets, fgBench;
    private static final List<Runnable> retired = new ArrayList<>();
    private static final int W = 3840, H = 2160;
    private static final boolean VALIDATE = Boolean.getBoolean("voxlumen.validate");

    private static void require(boolean ok, String problem) {
        if (!ok) throw new AssertionError(problem);
    }

    private static void vec(ByteBuffer b, float x, float y, float z, float w) {
        b.putFloat(x).putFloat(y).putFloat(z).putFloat(w);
    }

    private static float cameraStep() {
        return fgBackend != FrameGen.Backend.OFF && !fgBench ? .054f : .02f;
    }

    private static float cameraX(int index, float step) {
        if (tiles || progressive || glare || dof || shore || vanillaWater || lod || pipelines || mirrors || ao || stages || integrated) return 0;
        if (quality) return QualityScene.camera(index);
        return fgBench ? .36f * (float) Math.sin(index * .04) : index * step;
    }

    private static View header(Frame frame, int w, int h, RenderSize size, int index, int phases, boolean rr, float step) {
        var b = frame.sceneUpload.mapped.clear();
        for (int i = 0; i < Frame.HEADER; i += 4) b.putInt(i, 0);
        float x = cameraX(index, step);
        float dx = quality ? QualityScene.dx(index) : index == 0 ? 0 : x - cameraX(index - 1, step);
        for (int n = 0; n < 2; n++) {
            vec(b, 1, 0, 0, 1.2f);
            vec(b, 0, 1, 0, .675f);
            vec(b, 0, 0, -1, n == 0 ? 120 : (upscalerBackend != Upscaler.Backend.NATIVE ? 1 : 0));
        }
        vec(b, dx, 0, 0, index > 0 ? 1 : 0);
        vec(b, .36f, .48f, .8f, 1);
        vec(b, .43f, .67f, .97f, 1);
        b.putInt(size.width()).putInt(size.height()).putInt(w).putInt(h);
        int flags = Integer.getInteger("voxlumen.filter", 2) | (Integer.getInteger("voxlumen.paths", 1) << 8)
                | (rr ? View.RR_MODE_BIT : 0);
        b.putInt(index).putInt(2).putInt(flags).putInt(0);
        float jx = mode.jitter(index, 2, phases), jy = mode.jitter(index, 3, phases);
        float pjx = mode.jitter(Math.max(0, index - 1), 2, phases), pjy = mode.jitter(Math.max(0, index - 1), 3, phases);
        vec(b, jx, jy, pjx, pjy);
        b.position(Frame.HEADER);
        return new View(new net.minecraft.world.phys.Vec3(x, 0, 0),
                new org.joml.Vector3f(1, 0, 0), new org.joml.Vector3f(0, 1, 0), new org.joml.Vector3f(0, 0, -1),
                1.2f, .675f, jx, jy, size, CameraMedium.AIR, 0f);
    }

    private static void fillMesh(ByteBuffer dst) {
        // One packed Indigo-style instance, including the extension's separate vertex tint.
        var in = ByteBuffer.allocate(32 + 128).order(ByteOrder.nativeOrder());
        in.putInt(0, 0x070707).putInt(4, -1).putInt(20, 0);
        for (int i = 0; i < 4; i++) {
            float u = (i == 1 || i == 2) ? 1 : 0, v = i >= 2 ? 1 : 0;
            in.position(32 + i * 32);
            in.putFloat((u - .5f) * 2.5f).putFloat((v - .5f) * 2.5f).putFloat(-3)
              .putFloat(u).putFloat(v).putInt(0xff1230f0);
        }
        in.clear();
        Geometry.decode(in, 1, 32, 128, 0, List.of(), new BlockSpriteIndex()).write(dst.clear());
        require(dst.position() == Geometry.QUAD, "Mesh capture");
    }

    private static void render(VkDevice d, int family, VkQueue q, int compFamily, VkQueue compQ,
                               VkCommandBuffer cmd, int w, int h, boolean sr, int frames) throws Exception {
        // Always exercise the single-queue fallback. Test the real async path separately below.
        var gpu = new Gpu(d, family, null, retired::add);
        var stats = new FrameStats();
        var noiseProbe = nrd ? new NrdProbe() : null;
        var directProbe = restir ? new DirectProbe() : null;
        var indirectProbe = gi ? new IndirectProbe() : null;
        var aoProbe = ao ? new AoProbe() : null;
        var tileProbe = tiles ? new TileProbe() : null;
        var shoreProbe = shore ? new ShoreProbe() : null;
        var tileCache = tiles ? tileProbe.tiles : (gi || ao || glare || dof || stages) && !sr ? new NativeTiles() : null;
        var lens = dof ? new DofProbe() : null;
        boolean useFg = fgBackend != FrameGen.Backend.OFF;
        try (var accel = new Accel(gpu); var kernels = new Kernels(gpu);
             var live = new Frame(gpu, accel, kernels.descriptors, 1024);
             var capture = progressive ? new Frame(gpu, accel, kernels.descriptors, 1024) : null;
             var replay = progressive ? new Frame(gpu, accel, kernels.descriptors, 1024) : null;
             var image = kernels.new Images(w, h, upscalerBackend, mode, useFg);
             var accumulation = progressive ? new ProgressiveProbe(gpu) : null;
             var liquid = weather || ice || storm || caustics || volumetric || shore || vanillaWater || stages ? new WaterPass(gpu) : null;
             var marks = shore ? gpu.upload(ShoreProbe.META_BYTES, Gpu.COPY) : null;
             var shoreInputs = shore ? gpu.upload(2*image.guides.bytes, Gpu.COPY) : null;
             var radiance = tiles || heat || storm || caustics || volumetric || emission || labPbr || mirrors || lod || integrated ? gpu.upload(image.guides.bytes, Gpu.COPY) : null;
             var shafts = caustics ? gpu.upload(WaterPass.pathBytes(image.input), Gpu.COPY) : null;
             var probe = water ? new WaterProbe(gpu, w, h) : null;
             var portals = portal ? new PortalProbe() : null;
             var materialProbe = labPbr ? new LabPbrProbe() : null;
             var mirrorProbe = mirrors ? new MirrorProbe() : null;
             var terrainLayer = lod || pipelines ? new LodProbe(gpu) : null;
             var relief = labPbr || mirrors ? gpu.upload(image.guides.bytes, Gpu.COPY) : null;
             var lakeSamples = storm && image.isRayReconstruction() ? gpu.upload(image.guides.bytes, Gpu.COPY) : null;
             var irradiance = (nrd || gi) && !image.isRayReconstruction() ? gpu.upload(image.guides.bytes, Gpu.COPY) : null;
             var giRaw = gi ? gpu.upload(image.guides.bytes, Gpu.COPY) : null;
             var atlas = new StorageImage(gpu, vanillaWater ? VanillaWaterProbe.ATLAS : labPbr ? LabPbrProbe.ATLAS : emission ? EmissionProbe.ATLAS : heat ? HeatProbe.ATLAS : grass ? 32 : shore ? 16 : 1,
                     heat ? 32 : grass || emission || labPbr || vanillaWater || shore ? 16 : 1, VK_FORMAT_R8G8B8A8_UNORM,
                     VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
             var output = new StorageImage(gpu, w, h, VK_FORMAT_R8G8B8A8_UNORM,
                     VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
             var readback = gpu.upload(pipelines ? PipelineProbe.READ_BYTES : fullImage() ? w * h * 4 : exposure ? 16 : 12, Gpu.COPY);
             var original = stages ? gpu.upload(w * h * 4, Gpu.COPY) : null;
             var motion = useFg ? new FrameGenerationProbe(gpu, w, h, fgMultiplier) : null;
             var fg = useFg ? new FrameGen.Session(gpu, fgBackend, w, h, image.input.width(), image.input.height(),
                     VK_FORMAT_R8G8B8A8_UNORM) : null) {
            if (sr) require(image.upscaler != null, upscalerBackend.label + " initialization failed for " + mode);
            if (useFg) require(fg != null && fg.available(), fgBackend.label + " initialization failed");
            RenderSize size = image.input;
            long[] textures = new long[Dynamic.TEXTURES];
            Arrays.fill(textures, atlas.view);
            View prevView = null;
            var surfaces = integrated ? new IntegratedProbe() : null;
            for (int f = 0; f < frames; f++) try (var s = MemoryStack.stackPush()) {
                if (f > 0) check(vkResetCommandBuffer(cmd, 0), "reset");
                check(vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()
                        .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "begin");
                atlas.transition(cmd, VK_IMAGE_LAYOUT_GENERAL);
                output.transition(cmd, VK_IMAGE_LAYOUT_GENERAL);
                if (f == 0 && heat) HeatProbe.atlas(gpu, cmd, atlas);
                else if (f == 0 && emission) EmissionProbe.atlas(gpu, cmd, atlas);
                else if (emission && f == EmissionProbe.EYES) EmissionProbe.eyeTextures(gpu, cmd, textures);
                else if (f == 0 && portal) portals.upload(gpu, cmd, textures);
                else if (f == 0 && grass) TerrainProbe.atlas(gpu, cmd, atlas);
                else if (f == 0 && shore) ShoreProbe.atlas(gpu, cmd, atlas);
                else if (f == 0 && vanillaWater) VanillaWaterProbe.atlas(gpu,cmd,atlas);
                else if (f == 0 && labPbr) LabPbrProbe.atlas(gpu, cmd, atlas);
                else if (f == 0) {
                    var clear = VkClearColorValue.calloc(s).float32(s.floats(1, 1, 1, 1));
                    var ranges = VkImageSubresourceRange.calloc(1, s).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                    vkCmdClearColorImage(cmd, atlas.image, VK_IMAGE_LAYOUT_GENERAL, clear, ranges);
                }
                if (terrainLayer != null && (f == 0 || lod && LodProbe.refit(f)))
                    terrainLayer.upload(gpu, cmd, textures, f);
                if (lod && f == LodProbe.BED) terrainLayer.uploadBed(gpu, cmd, textures);
                Gpu.sync(cmd);
                var frame = progressive && f == ProgressiveProbe.FROZEN ? capture : live;
                frame.start(cmd, stats, nrd || restir || gi || ao || integrated);
                if (shore && f == ShoreProbe.RR) image.upscaler = new ShoreProbe.Input(image, shoreInputs);
                View currentView = header(frame, w, h, size, f, image.jitterPhases(), image.isRayReconstruction(), cameraStep());
                accel.begin();
                int quads, opaque = 0;
                float x = -cameraX(f, cameraStep()), y = 0, z = 0;
                int self = 0, hands = 0;
                if (progressive) {
                    quads = accumulation.mesh(frame, f);
                } else if (tiles) {
                    quads = tileProbe.mesh(frame, f);
                    if(f>=TileProbe.SWING)self=1;
                } else if (vanillaWater) {
                    quads = VanillaWaterProbe.mesh(frame,f,liquid,size);
                } else if (shore) {
                    quads = shoreProbe.mesh(frame, f, liquid, size);
                    if (f == ShoreProbe.RR || f == ShoreProbe.RR + 1) opaque = 2;
                    self = 1;
                    hands = ShoreProbe.holding(f) ? 1 : 0;
                } else if (portal) {
                    quads = portals.mesh(frame, f);
                    x = 0;
                } else if (dof) {
                    if (!sr) image.enableNativeGuides(f == DofProbe.GUIDES);
                    quads = lens.mesh(frame, f, w, h);
                    hands = 1;
                } else if (glare) {
                    quads = GlareProbe.mesh(frame, f, sr);
                } else if (heat) {
                    quads = HeatProbe.mesh(frame, f);
                    opaque = HeatProbe.opaque;
                    x = 0;
                } else if (water) {
                    quads = probe.prepare(frame, size, f); opaque = f >= WaterProbe.ICE_FIRST ? 1 : quads - 1;
                    x = (float) -probe.eye.x; y = (float) -probe.eye.y; z = (float) -probe.eye.z;
                } else if (caustics) {
                    var eye = CausticProbe.mesh(frame, f, liquid, size);
                    self = CausticProbe.actorCount(f);
                    quads = frame.dynamicUpload.mapped.position() / Geometry.QUAD - self;
                    x = (float) -eye.x; y = (float) -eye.y; z = (float) -eye.z;
                } else if (ice) {
                    quads = IceProbe.mesh(frame, f, liquid, size);
                    x = 0;
                } else if (stages) {
                    quads = StageDebugProbe.mesh(frame, image, liquid, f);
                } else if (ao) {
                    quads = aoProbe.mesh(frame, f);
                    self = frame.dynamicUpload.mapped.position() / Geometry.QUAD - quads;
                } else if (gi) {
                    quads = giEdge ? indirectProbe.edge(frame, f) : indirectProbe.mesh(frame, f);
                    x = 0;
                } else if (restir) {
                    quads = directProbe.mesh(frame, image, f);
                    x = 0;
                } else if (nrd) {
                    quads = noiseProbe.mesh(frame, f);
                    x = 0;
                } else if (denoise) {
                    quads = DenoiseProbe.mesh(frame, f);
                    x = 0;
                } else if (orbit) {
                    quads = OrbitProbe.mesh(frame, f);
                    x = 0;
                } else if (atmosphere) {
                    quads = blockClouds ? BlockCloudProbe.mesh(frame, f) : AtmosphereProbe.mesh(frame, f);
                    x = 0;
                } else if (volumetric) {
                    quads = VolumeProbe.mesh(frame, f, liquid, size);
                    hands = frame.dynamicUpload.mapped.position() / Geometry.QUAD - quads;
                    x = 0;
                } else if (exposure) {
                    quads = ExposureProbe.mesh(frame, f);
                    hands = frame.dynamicUpload.mapped.position() / Geometry.QUAD - quads;
                    x = 0;
                } else if (lightning) {
                    quads = LightningProbe.mesh(frame, f);
                    x = 0;
                } else if (storm) {
                    quads = StormProbe.mesh(frame, f, liquid, size);
                    x = 0;
                } else if (weather) {
                    quads = WeatherProbe.mesh(frame, f, liquid, size);
                    x = 0;
                } else if (pipelines) {
                    PipelineProbe.mesh(frame, f);
                    quads = 4; opaque = 2; hands = 1;
                } else if (lod) {
                    quads = terrainLayer.mesh(frame, cmd, f);
                    if (f < LodProbe.BED) opaque = quads;
                } else if (lighting) {
                    quads = LightingProbe.mesh(frame, f);
                    opaque = LightingProbe.opaqueQuads(f);
                    self = LightingProbe.selfQuads();
                    hands = frame.dynamicUpload.mapped.position() / Geometry.QUAD - quads - self;
                    x = 0;
                } else if (mirrors) {
                    quads = opaque = mirrorProbe.mesh(gpu, cmd, frame, f);
                } else if (integrated) {
                    quads = opaque = surfaces.mesh(frame, f);
                } else if (labPbr) {
                    quads=materialProbe.mesh(gpu,cmd,frame,f);
                    x=0;
                } else if (emission) {
                    quads = EmissionProbe.mesh(frame, f);
                    opaque = f >= EmissionProbe.FRUIT ? 0 : quads - 2;
                    x = 0;
                } else if (grass) {
                    var terrain = TerrainProbe.grass(5, 0x39);
                    quads = terrain.quads(); opaque = terrain.opaque();
                    terrain.write(frame.dynamicUpload.mapped.clear());
                    x = -1; y = -.5f; z = -3;
                    frame.sceneUpload.mapped.putInt(164, 1);
                } else if (lamp) {
                    quads = TerrainProbe.lampMesh(frame, f);
                    opaque = quads;
                    x = -.5f; y = -.5f; z = -3.5f;
                } else if (quality) quads = QualityScene.mesh(frame.dynamicUpload.mapped);
                else { quads = 1; fillMesh(frame.dynamicUpload.mapped); }
                int distant = terrainLayer != null ? frame.distant.plan(frame.sceneUpload.mapped) : 0;
                accel.ensureIndices(cmd, Math.max(Math.max(distant, quads), Math.max(self, hands)));
                Gpu.copy(cmd, frame.dynamicUpload, 0, frame.dynamic, 0, frame.dynamicUpload.mapped.position());
                Accel.uploadsReady(cmd);
                // Lighting includes transparent, opaque and particle actors on a
                // white atlas. Exercise both index lists even on this small fixture.
                Accel.Structure blas;
                // Classified actor lists share IDs from zero. Terrain with a fixed
                // opaque prefix needs the regular BLAS and its original group offsets.
                var batch = shore && opaque == 0 && (f & 1) == 0 ? accel.new Batch(s) : null;
                if (batch != null) {
                    blas = batch.add(frame.actors, quads, frame.dynamic.address, 0);
                } else if ((lighting || emission) && opaque == 0) {
                    long indices = kernels.classifyActors(cmd, frame, textures, quads);
                    blas = accel.rebuild(cmd, frame.actors, false, quads, frame.dynamic.address, indices);
                } else {
                    var build = accel.new Build(s, false, quads, opaque, false);
                    blas = frame.actors.fit(build);
                    build.record(cmd, blas, frame.dynamic.address);
                }
                int mask = (water && f >= WaterProbe.BODY_FIRST ? 1 | WaterPass.ACTOR_MASK : 1) | WaterPass.STATIC_MASK;
                var caster = blas;
                if (shore && f == ShoreProbe.RR + 1) {
                    int count = ShadowCasters.prefix(frame.dynamicUpload.mapped, 0, quads, opaque);
                    if (count != 6 || hands != 0) throw new AssertionError("Expected floor, wall, tinted pane and three cutouts");
                    frame.beginCasters();
                    var build = accel.new Build(s, false, count, opaque, false);
                    caster = frame.hands.fit(build);
                    build.record(cmd, caster, frame.dynamic.address);
                }
                frame.add(blas, frame.dynamic.address, opaque, mask, x, y, z,
                        lighting ? LightingProbe.opaqueOwners(f) : -1, caster);
                if (self > 0) {
                    long selfAddress = frame.dynamic.address + (long) quads * Geometry.QUAD;
                    var body = batch == null ? accel.rebuild(cmd, frame.self, false, self, selfAddress)
                            : batch.add(frame.self, self, selfAddress, 0);
                    frame.add(body, selfAddress, 0, 16 | WaterPass.ACTOR_MASK, 0, 0, 0);
                }
                if (hands > 0) {
                    var camera = new View(net.minecraft.world.phys.Vec3.ZERO, new org.joml.Vector3f(1, 0, 0),
                            new org.joml.Vector3f(0, 1, 0), new org.joml.Vector3f(0, 0, -1), 1.2f, .675f, 0, 0, size, CameraMedium.AIR, 0);
                    camera.writeHandRange(frame.sceneUpload.mapped, frame.dynamicUpload.mapped, quads + self);
                    if (lighting && f == 39) frame.sceneUpload.mapped.putInt(Frame.VIEW_BYTES - 16, size.width() << 16)
                            .putInt(Frame.VIEW_BYTES - 12, size.height() << 16);
                    long handAddress = frame.dynamic.address + (long) (quads + self) * Geometry.QUAD;
                    var hand = batch == null ? accel.rebuild(cmd, frame.hands, false, hands, handAddress)
                            : batch.add(frame.hands, hands, handAddress, 0);
                    frame.add(hand, handAddress, 0, 2, 0, 0, 0);
                }
                if (batch != null) batch.record(cmd);
                var scene = frame.sceneUpload.mapped;
                // Probes may override the camera jitter and flags in the uploaded header.
                if (image.isRayReconstruction()) scene.putInt(Frame.FLAGS_OFFSET, scene.getInt(Frame.FLAGS_OFFSET) | View.RR_MODE_BIT);
                if (exposure || storm || lightning || caustics || volumetric || heat || orbit) {
                    currentView = new View(net.minecraft.world.phys.Vec3.ZERO, currentView.right(), currentView.up(),
                            currentView.forward(), currentView.tanX(), currentView.tanY(), scene.getFloat(176),
                            scene.getFloat(180), size, CameraMedium.AIR, 0);
                }
                // Isolate the optical controls from probes with exact radiance or colour targets.
                if (!glare && !quality) scene.putFloat(Frame.EFFECTS + 24, -1).putFloat(Frame.EFFECTS + 28, -1);
                if (shore) shoreProbe.schedule(frame, f, kernels.lighting);
                if (lighting) LightingProbe.rangeLights(frame, currentView, f);
                if (restir) directProbe.append(frame, f);
                var lodBuild = terrainLayer != null ? frame.distant.attach(frame, s) : null;
                frame.uploadScene(cmd, tiles ? tileProbe.tiles : progressive ? accumulation.tiles : tileCache);
                Accel.uploadsReady(cmd);
                if (lodBuild != null) frame.distant.record(cmd, frame, kernels, textures, lodBuild);
                if (lod) LodProbe.checkBuild(lodBuild, f);
                if (shore && (f == ShoreProbe.RR || f == ShoreProbe.RR + 1 || f >= ShoreProbe.HELD)) {
                    boolean seed = f == ShoreProbe.RR || f == ShoreProbe.HELD;
                    if (!seed && !kernels.lighting.useVisibility(frame, currentView))
                        throw new AssertionError("Missing dense shore shadow path");
                    // Build the static boxes from a different origin, then
                    // translate them back on the optimized half of the pair.
                    // The test reuses one mutable BLAS. Cross the anchor
                    // margin when switching to a different synthetic mesh.
                    var eye = new net.minecraft.world.phys.Vec3(f == ShoreProbe.HELD ? -.75 : seed ? .375 : 0, 0, 0);
                    var anchor = frame.visibility.begin(gpu, eye);
                    if (!frame.visibility.addTerrain(blas, frame.dynamic.address, 0, quads, opaque, x - (float) anchor.x, y, z))
                        throw new AssertionError("Missing shore shadow geometry");
                    if (frame.visibility.rebuildTerrain() != seed)
                        throw new AssertionError("Unexpected terrain shadow rebuild");
                    int moving = self;
                    if (f >= ShoreProbe.HELD) {
                        var data = frame.dynamicUpload.mapped;
                        if (!frame.visibility.groupActors(data.slice(quads * Geometry.QUAD, self * Geometry.QUAD)
                                .order(data.order()), self)) throw new AssertionError("Missing grouped shore actor");
                        moving = 0;
                    } else if (!frame.visibility.add(frame.dynamic.address + (long) quads * Geometry.QUAD, 1, self, 0, 0, 0, 0))
                        throw new AssertionError("Missing shore shadow actor");
                    frame.visibility.build(cmd, gpu, accel, kernels.layout, kernels.lighting.shadowBounds, moving);
                } else if (shore && f == ShoreProbe.RR + 2) {
                    frame.visibility.begin(gpu, net.minecraft.world.phys.Vec3.ZERO);
                    if (!frame.visibility.rebuildTerrain()) throw new AssertionError("Stale shadow terrain after removal");
                }
                Accel.bottomReady(cmd);
                var tlas = accel.rebuild(cmd, frame.tlas, true, frame.count(), frame.instances.address);
                if (shore) frame.buildCasters(cmd, accel);
                Accel.topReady(cmd);
                boolean reset = f == 0 || emission || portal || vanillaWater || (denoise || nrd || gi || ao || stages || ice || exposure || atmosphere || storm || lightning || caustics || volumetric || heat || orbit || glare || integrated) && scene.getFloat(108) == 0;
                if (progressive && f == ProgressiveProbe.FROZEN) {
                    accumulation.still = new OfflineRender(frame, currentView, tlas, textures, ProgressiveProbe.STILL);
                    reset = true;
                } else if (progressive && f > ProgressiveProbe.FROZEN && f < ProgressiveProbe.RETURN) {
                    // The live scene above keeps moving while a different slot renders the captured TLAS.
                    frame.end(cmd);
                    frame = replay;
                    frame.start(cmd, stats);
                    accumulation.still.replay(cmd, frame);
                    tlas = accumulation.still.tlas;
                    currentView = accumulation.still.view;
                } else if (progressive && f == ProgressiveProbe.RETURN) reset = true;
                kernels.record(cmd, frame, tlas, textures, image, size, (f & 1) != 0, output.image, currentView, reset,
                        exposure ? ExposureProbe.time(f) : dof ? DofProbe.time(f) : nrd || gi || ao ? (f+1)*16_666_667L : System.nanoTime());
                if (shore && (scene.getLong(Frame.SHADOWS) != 0) != (f == ShoreProbe.RR + 1))
                    throw new AssertionError("Unexpected shadow TLAS on frame " + f);
                if (shore && (scene.getLong(Frame.SHADOWS + 8) != 0) != (f == ShoreProbe.RR + 1 || f == ShoreProbe.HELD + 1))
                    throw new AssertionError("Unexpected shadow cell buffer on frame " + f);
                if (shore && (f == ShoreProbe.RR || f == ShoreProbe.RR + 1)) {
                    int phase=Frame.HEADER + 16*scene.getInt(Frame.LIGHT_GRID) - 4;
                    if ((scene.getInt(phase)>>>8 != 0) != (f == ShoreProbe.RR + 1))
                        throw new AssertionError("Unexpected scattering index on frame " + f);
                }
                int genCount = 0;
                if (fg != null) {
                    fg.captureWorld(cmd, output.image, image.depthImage(), image.motionImage(), currentView, prevView, reset);
                    genCount = fg.generate(cmd, output.image, fgMultiplier);
                }
                frame.end(cmd);
                if (gi) Gpu.copy(cmd, image.samples, 0, giRaw, 0, giRaw.bytes);
                if (irradiance != null) Gpu.copy(cmd, (f & 1) != 0 ? image.historyA : image.historyB, 0,
                        irradiance, 0, irradiance.bytes);
                if (lakeSamples != null && StormProbe.lake(f))
                    Gpu.copy(cmd, image.samples, 0, lakeSamples, 0, lakeSamples.bytes);
                if (exposure && ExposureProbe.enabled(f)) Gpu.copy(cmd, image.samples, image.exposureOffset, readback, 12, Float.BYTES);
                if (tiles) {
                    if (f >= TileProbe.PAN) Gpu.copy(cmd, image.samples, 0, radiance, 0, radiance.bytes);
                } else if (radiance != null && (!heat || HeatProbe.switching(f))) Gpu.copy(cmd, image.guides, 0, radiance, 0, radiance.bytes);
                if (water) probe.copy(cmd);
                if (caustics && liquid.scatter())
                    Gpu.copy(cmd, liquid.field(), WaterPass.PATH_OFFSET, shafts, 0, shafts.bytes);
                if (pipelines) PipelineProbe.copy(cmd, image, readback, f);
                if (labPbr || mirrors) Gpu.copy(cmd, image.samples, 0, relief, 0, relief.bytes);
                if (shore && (f >= ShoreProbe.RR || ShoreProbe.submerged(f))) {
                    Gpu.copy(cmd, image.samples, image.queueOffset, marks, 0, 16);
                    Gpu.copy(cmd, image.samples, image.shoreOffset, marks, 16, 16);
                } else if (shore && f >= 3) Gpu.copy(cmd, image.samples, image.exposureOffset + 16, marks, 0, marks.bytes);
                if (progressive) accumulation.copy(cmd, image);
                boolean fullImage = fullImage();
                var copy = VkBufferImageCopy.calloc(fullImage ? 1 : 3, s);
                if (fullImage) {
                    copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                    copy.imageExtent().set(w, h, 1);
                } else for (int i = 0; i < 3; i++) {
                    var r = copy.get(i).bufferOffset(i * 4L);
                    r.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                    r.imageOffset().set(i == 0 ? w / 2 : i == 1 ? w / 10 : w * 9 / 10,
                            i == 0 ? h / 2 : i == 1 ? h * 8 / 10 : h / 5, 0);
                    r.imageExtent().set(1, 1, 1);
                }
                vkCmdCopyImageToBuffer(cmd, output.image, VK_IMAGE_LAYOUT_GENERAL, readback.handle, copy);
                if (stages) vkCmdCopyImageToBuffer(cmd, image.output.image, VK_IMAGE_LAYOUT_GENERAL, original.handle, copy);
                if (motion != null) motion.copy(cmd, output.image, fg.generated, genCount);
                Gpu.barrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_HOST_READ_BIT);
                check(vkEndCommandBuffer(cmd), "end");
                var submit = VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(cmd.address()));
                var fence = s.callocLong(1);
                check(vkCreateFence(d, VkFenceCreateInfo.calloc(s).sType$Default(), null, fence), "fence");
                try {
                    check(vkQueueSubmit(q, submit, fence.get(0)), "submit");
                    check(vkWaitForFences(d, fence, true, 30_000_000_000L), "wait for single test submission");
                } finally { vkDestroyFence(d, fence.get(0), null); }
                retired.forEach(Runnable::run); retired.clear();
                prevView = currentView;
                if (stages) {
                    require(!sr || image.upscaler.active(), "No upscaler in render stage test");
                    StageDebugProbe.verify(frame, image, readback.mapped, original.mapped, f);
                    continue;
                }
                if (ao) {
                    aoProbe.verify(frame, image, readback.mapped, f, mode);
                    continue;
                }
                if (gi) {
                    if (giEdge) indirectProbe.verifyEdge(image, giRaw.mapped, f);
                    else indirectProbe.verify(frame, image, readback.mapped, giRaw.mapped, irradiance.mapped, f);
                    continue;
                }
                if (restir) {
                    directProbe.verify(frame, readback.mapped, f);
                    continue;
                }
                if (ice) {
                    require(!sr || image.upscaler.active(), "No upscaler in ice test");
                    IceProbe.pixels(readback.mapped, f, sr);
                    continue;
                }
                if (nrd) {
                    require(!sr || image.upscaler.active(), "No upscaler in NRD test");
                    noiseProbe.verify(frame, image, readback.mapped, irradiance == null ? null : irradiance.mapped, f, sr);
                    continue;
                }
                if (denoise) {
                    require(!sr || image.upscaler.active(), "No upscaler in denoiser test");
                    DenoiseProbe.pixels(readback.mapped, f, sr);
                    continue;
                }
                if (grass) { TerrainProbe.grassPixels(readback.mapped); continue; }
                if (emission) { EmissionProbe.pixels(radiance.mapped, f); continue; }
                if (mirrors) { mirrorProbe.pixels(radiance.mapped, relief.mapped, f); continue; }
                if (integrated) { surfaces.verify(frame, readback.mapped, radiance.mapped, f); continue; }
                if (labPbr) { LabPbrProbe.pixels(radiance.mapped,relief.mapped,f); continue; }
                if (portal) { portals.pixels(readback.mapped, f); continue; }
                if (lamp) { TerrainProbe.lampPixels(readback.mapped, f); continue; }
                if (tiles) { tileProbe.verify(frame, f, readback.mapped, radiance.mapped); continue; }
                if (shore) { shoreProbe.verify(f, readback.mapped, marks.mapped, shoreInputs.mapped); continue; }
                if (vanillaWater) { VanillaWaterProbe.pixels(readback.mapped,f); continue; }
                if (progressive) { accumulation.verify(frame, image, f, readback.mapped); continue; }
                if (dof) {
                    require(!sr || image.upscaler.active(), "No real upscaler in lens test");
                    lens.pixels(frame, readback.mapped, f, w, h, sr);
                    continue;
                }
                if (glare) {
                    require(!sr || image.upscaler.active(), "No real upscaler in glare test");
                    GlareProbe.pixels(frame, readback.mapped, f, w, h, sr);
                    continue;
                }
                if (lighting) { LightingProbe.pixels(readback.mapped, f); continue; }
                if (pipelines) { PipelineProbe.verify(readback.mapped, f); continue; }
                if (lod) { LodProbe.pixels(readback.mapped, radiance.mapped, f); continue; }
                if (water) { probe.verify(f, readback.mapped); continue; }
                if (weather) { WeatherProbe.pixels(readback.mapped, f); continue; }
                if (exposure || storm || lightning || caustics || volumetric || heat || orbit) {
                    require(!sr || image.upscaler.active(), "No real " + upscalerBackend + " evaluation in environmental probe");
                    if (heat) HeatProbe.pixels(readback.mapped, radiance.mapped, size, f, mode);
                    else if (orbit) OrbitProbe.pixels(readback.mapped, f, sr);
                    else if (exposure) ExposureProbe.pixels(readback.mapped, f);
                    else if (lightning) LightningProbe.pixels(readback.mapped, f, mode);
                    else if (volumetric) VolumeProbe.pixels(readback.mapped, radiance.mapped, size, f, mode);
                    else if (caustics) CausticProbe.pixels(readback.mapped, radiance.mapped, shafts.mapped, size, f, mode);
                    else {
                        if (lakeSamples != null && StormProbe.lake(f)) StormProbe.reflections(radiance.mapped, lakeSamples.mapped);
                        StormProbe.pixels(readback.mapped, radiance.mapped, f, mode);
                    }
                    continue;
                }
                if (atmosphere) {
                    require(!sr || image.upscaler.active(), "No upscaler in grading test");
                    if (blockClouds) BlockCloudProbe.pixels(readback.mapped, f);
                    else AtmosphereProbe.pixels(readback.mapped, f);
                    continue;
                }
                if (quality) {
                    require(!sr || image.upscaler.active(), "No upscaler in chart test");
                    QualityScene.read(readback.mapped, f);
                    continue;
                }
                int center = readback.mapped.getInt(0), sky = readback.mapped.getInt(4), bottom = readback.mapped.getInt(8);
                if (!fgBench) {
                    System.out.printf("GPU smoke %s %dx%d -> %dx%d frame %d | ABGR center %08x sky %08x horizon %08x%n",
                            image.mode(), size.width(), size.height(), w, h, f, center, sky, bottom);
                }
                require(!sr || image.upscaler.active(), "No real upscaler evaluation");
                require((center >>> 24) == 255 && (sky >>> 24) == 255 && (bottom >>> 24) == 255, "Output alpha");
                require((center & 255) > ((center >>> 16) & 255) + 40 && (sky & 255) < ((sky >>> 16) & 255),
                        "Expected red triangle mesh and blue sky");
                if (motion != null) motion.checkFrame(f, fg.generated[0].format);
            }
            // Verify empty VkSubmitInfo fence drain (used by FrameGenSurface teardown) works without error/NPE.
            try (var s = MemoryStack.stackPush()) {
                var pFence = s.callocLong(1);
                check(vkCreateFence(d, VkFenceCreateInfo.calloc(s).sType$Default(), null, pFence), "drain fence");
                try {
                    var emptySubmit = VkSubmitInfo.calloc(1, s).sType$Default();
                    check(vkQueueSubmit(q, emptySubmit, pFence.get(0)), "empty queue submit drain");
                    check(vkWaitForFences(d, pFence, true, 5_000_000_000L), "wait drain fence");
                } finally {
                    vkDestroyFence(d, pFence.get(0), null);
                }
            }
            if (motion != null) motion.finish(frames);
        }
        if (useFg && compQ != null && compFamily >= 0 && compFamily != family) {
            verifyAsyncComputeFg(d, family, q, compFamily, compQ, w, h, sr);
        }
    }

    /** End-to-end async compute FG + fg_flip (directStorage=true & false with BGRA8) + FrameGenPacer verification. */
    private static void verifyAsyncComputeFg(VkDevice d, int family, VkQueue q, int compFamily, VkQueue compQ,
                                             int w, int h, boolean sr) throws Exception {
        var gpu = new Gpu(d, family, compQ, compFamily, null, retired::add);
        int[] shared = gpu.sharedFamilies();
        int swapCount = 16;
        long[] swapImgs = new long[swapCount];
        long[] swapViews = new long[swapCount];
        long[] acquireSems = new long[swapCount];
        long[] presentSems = new long[swapCount];
        StorageImage[] mockSwap = new StorageImage[swapCount];
        long gfxPool = 0;
        VkCommandBuffer[] gfxCmds = new VkCommandBuffer[2];
        long[] gfxFences = new long[2];
        try (var s = MemoryStack.stackPush()) {
            var out = s.callocLong(1);
            check(vkCreateCommandPool(d, VkCommandPoolCreateInfo.calloc(s).sType$Default()
                    .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT), null, out), "async gfx pool");
            gfxPool = out.get(0);
            var ptrs = s.mallocPointer(2);
            check(vkAllocateCommandBuffers(d, VkCommandBufferAllocateInfo.calloc(s).sType$Default()
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandPool(gfxPool).commandBufferCount(2), ptrs), "async gfx cmds");
            for (int i = 0; i < 2; i++) {
                gfxCmds[i] = new VkCommandBuffer(ptrs.get(i), d);
                check(vkCreateFence(d, VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT), null, out), "async fence");
                gfxFences[i] = out.get(0);
            }
            var sci = VkSemaphoreCreateInfo.calloc(s).sType$Default();
            for (int i = 0; i < swapCount; i++) {
                mockSwap[i] = new StorageImage(gpu, w, h, VK_FORMAT_B8G8R8A8_UNORM,
                        VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, shared);
                swapImgs[i] = mockSwap[i].image;
                swapViews[i] = mockSwap[i].view;
                check(vkCreateSemaphore(d, sci, null, out), "mock acquire sem");
                acquireSems[i] = out.get(0);
                check(vkCreateSemaphore(d, sci, null, out), "mock present sem");
                presentSems[i] = out.get(0);
            }
        }
        try {
            // Test both directStorage=true (direct BGRA8 compute write) and directStorage=false (staging + RB swizzle + copy)
            for (boolean directStorage : new boolean[]{true, false}) {
                var presentTimes = Collections.synchronizedList(new ArrayList<Long>());
                int[] presentedImages = {0};
                try (var accel = new Accel(gpu); var kernels = new Kernels(gpu);
                     var frame0 = new Frame(gpu, accel, kernels.descriptors, 1024);
                     var frame1 = new Frame(gpu, accel, kernels.descriptors, 1024);
                     var image = kernels.new Images(w, h, upscalerBackend, mode, true);
                     var atlas = new StorageImage(gpu, 1, 1, VK_FORMAT_R8G8B8A8_UNORM,
                             VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
                     var output = new StorageImage(gpu, w, h, VK_FORMAT_R8G8B8A8_UNORM,
                             VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
                     var motion = new FrameGenerationProbe(gpu, w, h, fgMultiplier);
                     var fg = new FrameGen.Session(gpu, fgBackend, w, h, image.input.width(), image.input.height(),
                             VK_FORMAT_R8G8B8A8_UNORM);
                     var pacer = new FrameGenPacer(d, (sc, idx, waitSem, pid, frameId) -> {
                         presentTimes.add(System.nanoTime());
                         presentedImages[0]++;
                         return true;
                     })) {
                    Frame[] ring = {frame0, frame1};
                    var stats = new FrameStats();
                    RenderSize size = image.input;
                    long[] textures = new long[Dynamic.TEXTURES];
                    Arrays.fill(textures, atlas.view);
                    View prevView = null;
                    int swapCursor = 0;
                    int lastGenSwapIdx = -1;
                    long lastDone = 0;
                    require(fg.generated.length == 1, "Async FG needs only one temporary output");
                    // Include multiple complete rotations through every FFX intermediate and snapshot slot.
                    int totalFrames = fgBackend == FrameGen.Backend.FSR_FG ? 32 : 10;
                    // Keep the mesh in view and each sub-frame separated by several pixels.
                    float step = totalFrames > 14 ? .032f : cameraStep();
                    for (int f = 0; f < totalFrames; f++) try (var s = MemoryStack.stackPush()) {
                        int rSlot = f & 1;
                        check(vkWaitForFences(d, s.longs(gfxFences[rSlot]), true, 30_000_000_000L), "wait async gfx fence");
                        check(vkResetFences(d, s.longs(gfxFences[rSlot])), "reset async gfx fence");
                        var gCmd = gfxCmds[rSlot];
                        check(vkResetCommandBuffer(gCmd, 0), "reset async gfx cmd");
                        check(vkBeginCommandBuffer(gCmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()
                                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "begin async gfx cmd");
                        atlas.transition(gCmd, VK_IMAGE_LAYOUT_GENERAL);
                        output.transition(gCmd, VK_IMAGE_LAYOUT_GENERAL);
                        if (f == 0) {
                            var clear = VkClearColorValue.calloc(s).float32(s.floats(1, 1, 1, 1));
                            var ranges = VkImageSubresourceRange.calloc(1, s).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                            vkCmdClearColorImage(gCmd, atlas.image, VK_IMAGE_LAYOUT_GENERAL, clear, ranges);
                        }
                        Gpu.sync(gCmd);
                        var fr = ring[rSlot];
                        fr.start(gCmd, stats);
                        View curView = header(fr, w, h, size, f, image.jitterPhases(), image.isRayReconstruction(), step);
                        accel.begin();
                        fillMesh(fr.dynamicUpload.mapped);
                        accel.ensureIndices(gCmd, 1);
                        Gpu.copy(gCmd, fr.dynamicUpload, 0, fr.dynamic, 0, fr.dynamicUpload.mapped.position());
                        Accel.uploadsReady(gCmd);
                        var build = accel.new Build(s, false, 1, 0, false);
                        var blas = fr.actors.fit(build);
                        build.record(gCmd, blas, fr.dynamic.address);
                        fr.add(blas, fr.dynamic.address, 0, 1 | WaterPass.STATIC_MASK, -f * step, 0, 0);
                        fr.uploadScene(gCmd);
                        Accel.uploadsReady(gCmd);
                        Accel.bottomReady(gCmd);
                        var tlas = accel.rebuild(gCmd, fr.tlas, true, fr.count(), fr.instances.address);
                        Accel.topReady(gCmd);
                        boolean reset = (f == 0);
                        kernels.record(gCmd, fr, tlas, textures, image, size, (f & 1) != 0, output.image, curView, reset);
                        long waitPrevComp = fg.nextSlotPrevDoneSeq();
                        fg.captureWorld(gCmd, output.image, image.depthImage(), image.motionImage(), curView, prevView, reset);
                        int fgSlot = fg.lastCapturedSlot();
                        int outCount = fg.plannedOutputCount(fgMultiplier);
                        long readySeq = fg.recordAsyncHandoff(gCmd, output.image);
                        lastDone = readySeq;
                        fr.end(gCmd);
                        check(vkEndCommandBuffer(gCmd), "end async gfx cmd");

                        // Signal binary acquireSems[0..outCount-1] + graphicsReadySem=readySeq in one submit on graphicsQueue
                        int[] imgIdx = new int[outCount];
                        long[] acq = new long[outCount];
                        long[] pres = new long[outCount];
                        long[] stageSeqs = new long[outCount];
                        for (int k = 0; k < outCount; k++) {
                            int idx = (swapCursor++) % swapCount;
                            imgIdx[k] = idx;
                            acq[k] = acquireSems[idx];
                            pres[k] = presentSems[idx];
                        }
                        var gfxSub = VkSubmitInfo2.calloc(1, s).sType$Default();
                        if (waitPrevComp > 0L) {
                            gfxSub.pWaitSemaphoreInfos(VkSemaphoreSubmitInfo.calloc(1, s).sType$Default()
                                    .semaphore(fg.computeDoneSemaphore()).value(waitPrevComp)
                                    .stageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR));
                        }
                        gfxSub.pCommandBufferInfos(VkCommandBufferSubmitInfo.calloc(1, s).sType$Default().commandBuffer(gCmd));
                        var sigs = VkSemaphoreSubmitInfo.calloc(1 + outCount, s);
                        sigs.get(0).sType$Default().semaphore(fg.graphicsReadySemaphore()).value(readySeq)
                                .stageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR);
                        for (int k = 0; k < outCount; k++) {
                            sigs.get(1 + k).sType$Default().semaphore(acq[k]).value(0L)
                                    .stageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
                        }
                        gfxSub.pSignalSemaphoreInfos(sigs);
                        check(vkQueueSubmit2KHR(q, gfxSub, gfxFences[rSlot]), "submit async gfx");

                        int produced = fg.submitAsyncCompute(fgSlot, readySeq, swapImgs, swapViews, directStorage,
                                VK_FORMAT_B8G8R8A8_UNORM, w, h, imgIdx, acq, presentSems, outCount, stageSeqs, 0L);
                        require(produced == outCount - 1, "Frame generation returned fallback images");
                        if (outCount > 1) {
                            lastGenSwapIdx = imgIdx[0];
                            pacer.enqueue(1L, imgIdx, pres, fg.presentReadySem, stageSeqs, 0L, outCount, produced, false);
                        }
                        // Consume mock presentSems on compQ so binary semaphores reset without stalling graphicsQueue
                        var drainSub = VkSubmitInfo2.calloc(1, s).sType$Default();
                        var pWaits = VkSemaphoreSubmitInfo.calloc(outCount, s);
                        for (int k = 0; k < outCount; k++) {
                            pWaits.get(k).sType$Default().semaphore(pres[k]).value(0L)
                                    .stageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
                        }
                        drainSub.pWaitSemaphoreInfos(pWaits);
                        check(vkQueueSubmit2KHR(compQ, drainSub, VK_NULL_HANDLE), "consume mock present sem");
                        prevView = curView;
                    }
                    pacer.flushAndWait();
                    fg.drainAsyncCompute();
                    require(lastGenSwapIdx >= 0 && presentedImages[0] == (totalFrames - 1) * fgMultiplier,
                            "Async FG did not present expected frames (got " + presentedImages[0] + ")");
                    // Include the previous real frame and every generated BGRA8 output after Y-flip.
                    try (var s = MemoryStack.stackPush()) {
                        check(vkWaitForFences(d, s.longs(gfxFences[0], gfxFences[1]), true, 30_000_000_000L), "wait before readback");
                        var gCmd = gfxCmds[0];
                        check(vkResetCommandBuffer(gCmd, 0), "reset rb cmd");
                        check(vkBeginCommandBuffer(gCmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()
                                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "begin rb cmd");
                        motion.copyPresented(gCmd, swapImgs, lastGenSwapIdx);
                        Gpu.barrier(gCmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                                VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_HOST_READ_BIT);
                        check(vkEndCommandBuffer(gCmd), "end rb cmd");
                        check(vkResetFences(d, s.longs(gfxFences[0])), "reset rb fence");
                        var readSubmit = VkSubmitInfo2.calloc(1, s).sType$Default()
                                .pWaitSemaphoreInfos(VkSemaphoreSubmitInfo.calloc(1, s).sType$Default()
                                        .semaphore(fg.computeDoneSemaphore()).value(lastDone)
                                        .stageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR))
                                .pCommandBufferInfos(VkCommandBufferSubmitInfo.calloc(1, s).sType$Default().commandBuffer(gCmd));
                        check(vkQueueSubmit2KHR(q, readSubmit, gfxFences[0]), "submit rb");
                        check(vkWaitForFences(d, s.longs(gfxFences[0]), true, 30_000_000_000L), "wait rb");
                    }
                    motion.checkPresented();
                    System.out.printf("  ASYNC FG %s (directStorage=%s) | ordered flipped BGRA8 outputs=%d | paced presents=%d%n",
                            fgBackend.label, directStorage, fgMultiplier, presentedImages[0]);
                }
            }
        } finally {
            try (var s = MemoryStack.stackPush()) {
                var pFence = s.callocLong(1);
                check(vkCreateFence(d, VkFenceCreateInfo.calloc(s).sType$Default(), null, pFence), "cleanup fence");
                check(vkQueueSubmit(q, VkSubmitInfo.calloc(1, s).sType$Default(), pFence.get(0)), "cleanup drain");
                check(vkWaitForFences(d, pFence, true, 10_000_000_000L), "cleanup wait");
                check(vkResetFences(d, pFence), "cleanup reset");
                check(vkQueueSubmit(compQ, VkSubmitInfo.calloc(1, s).sType$Default(), pFence.get(0)), "cleanup comp drain");
                check(vkWaitForFences(d, pFence, true, 10_000_000_000L), "cleanup comp wait");
                vkDestroyFence(d, pFence.get(0), null);
            }
            for (int i = 0; i < 2; i++) if (gfxFences[i] != 0) vkDestroyFence(d, gfxFences[i], null);
            for (int i = 0; i < swapCount; i++) {
                if (acquireSems[i] != 0) vkDestroySemaphore(d, acquireSems[i], null);
                if (presentSems[i] != 0) vkDestroySemaphore(d, presentSems[i], null);
                if (mockSwap[i] != null) mockSwap[i].close();
            }
            if (gfxPool != 0) vkDestroyCommandPool(d, gfxPool, null);
        }
    }

    /** Realistic 2-frames-in-flight 4K benchmark comparing FG Off vs Async Compute FG + FrameGenPacer. */
    private static void benchAsyncFg(VkDevice d, int family, VkQueue q, int compFamily, VkQueue compQ,
                                     int w, int h, int warmup, int measured) throws Exception {
        boolean useFg = fgBackend != FrameGen.Backend.OFF;
        var gpu = new Gpu(d, family, compQ, compFamily, null, retired::add);
        int[] shared = gpu.sharedFamilies();
        int swapCount = useFg ? 16 : 0;
        StorageImage[] mockSwap = new StorageImage[swapCount];
        long[] swapImgs = new long[swapCount];
        long[] swapViews = new long[swapCount];
        long[] acqSems = new long[swapCount];
        long[] presSems = new long[swapCount];
        long gfxPool = 0;
        VkCommandBuffer[] gfxCmds = new VkCommandBuffer[2];
        long[] gfxFences = new long[2];
        try (var s = MemoryStack.stackPush()) {
            var out = s.callocLong(1);
            check(vkCreateCommandPool(d, VkCommandPoolCreateInfo.calloc(s).sType$Default()
                    .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT), null, out), "bench gfx pool");
            gfxPool = out.get(0);
            var ptrs = s.mallocPointer(2);
            check(vkAllocateCommandBuffers(d, VkCommandBufferAllocateInfo.calloc(s).sType$Default()
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandPool(gfxPool).commandBufferCount(2), ptrs), "bench gfx cmds");
            for (int i = 0; i < 2; i++) {
                gfxCmds[i] = new VkCommandBuffer(ptrs.get(i), d);
                check(vkCreateFence(d, VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT), null, out), "bench fence");
                gfxFences[i] = out.get(0);
            }
            var sci = VkSemaphoreCreateInfo.calloc(s).sType$Default();
            for (int i = 0; i < swapCount; i++) {
                mockSwap[i] = new StorageImage(gpu, w, h, VK_FORMAT_B8G8R8A8_UNORM,
                        VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, shared);
                swapImgs[i] = mockSwap[i].image;
                swapViews[i] = mockSwap[i].view;
                check(vkCreateSemaphore(d, sci, null, out), "bench acq sem");
                acqSems[i] = out.get(0);
                check(vkCreateSemaphore(d, sci, null, out), "bench pres sem");
                presSems[i] = out.get(0);
            }
        }
        var presentTimestamps = Collections.synchronizedList(new ArrayList<Long>());
        try (var accel = new Accel(gpu); var kernels = new Kernels(gpu);
             var frame0 = new Frame(gpu, accel, kernels.descriptors, 1024);
             var frame1 = new Frame(gpu, accel, kernels.descriptors, 1024);
             var image = kernels.new Images(w, h, upscalerBackend, mode, useFg);
             var atlas = new StorageImage(gpu, 1, 1, VK_FORMAT_R8G8B8A8_UNORM,
                     VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
             var output = new StorageImage(gpu, w, h, VK_FORMAT_R8G8B8A8_UNORM,
                     VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
             var fg = useFg ? new FrameGen.Session(gpu, fgBackend, w, h, image.input.width(), image.input.height(),
                     VK_FORMAT_R8G8B8A8_UNORM) : null;
             var pacer = useFg ? new FrameGenPacer(d, (sc, idx, sem, pid, frameId) -> {
                 presentTimestamps.add(System.nanoTime());
                 return true;
             }) : null) {
            Frame[] ring = {frame0, frame1};
            var stats = new FrameStats();
            RenderSize size = image.input;
            long[] textures = new long[Dynamic.TEXTURES];
            Arrays.fill(textures, atlas.view);
            View prevView = null;
            int swapCursor = 0;
            require(upscalerBackend == Upscaler.Backend.NATIVE || image.upscaler != null, "Missing benchmark upscaler");
            require(!useFg || fg.maxMultiFrame + 1 >= fgMultiplier, "Unsupported FG benchmark multiplier");
            int total = warmup + measured;
            long tStart = 0;
            for (int f = 0; f < total; f++) try (var s = MemoryStack.stackPush()) {
                if (f == warmup) {
                    check(vkWaitForFences(d, s.longs(gfxFences[0], gfxFences[1]), true, 30_000_000_000L), "bench warmup");
                    if (fg != null) {
                        fg.drainAsyncCompute();
                        pacer.flushAndWait();
                    }
                    presentTimestamps.clear();
                    tStart = System.nanoTime();
                }
                int rSlot = f & 1;
                check(vkWaitForFences(d, s.longs(gfxFences[rSlot]), true, 30_000_000_000L), "bench wait");
                check(vkResetFences(d, s.longs(gfxFences[rSlot])), "bench reset");
                var gCmd = gfxCmds[rSlot];
                check(vkResetCommandBuffer(gCmd, 0), "bench cmd reset");
                check(vkBeginCommandBuffer(gCmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()
                        .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "bench cmd begin");
                atlas.transition(gCmd, VK_IMAGE_LAYOUT_GENERAL);
                output.transition(gCmd, VK_IMAGE_LAYOUT_GENERAL);
                if (f == 0) {
                    var clear = VkClearColorValue.calloc(s).float32(s.floats(1, 1, 1, 1));
                    var ranges = VkImageSubresourceRange.calloc(1, s).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                    vkCmdClearColorImage(gCmd, atlas.image, VK_IMAGE_LAYOUT_GENERAL, clear, ranges);
                }
                Gpu.sync(gCmd);
                var fr = ring[rSlot];
                fr.start(gCmd, stats);
                View curView = header(fr, w, h, size, f, image.jitterPhases(), image.isRayReconstruction(), .02f);
                accel.begin();
                int quads = QualityScene.mesh(fr.dynamicUpload.mapped);
                accel.ensureIndices(gCmd, quads);
                Gpu.copy(gCmd, fr.dynamicUpload, 0, fr.dynamic, 0, fr.dynamicUpload.mapped.position());
                Accel.uploadsReady(gCmd);
                var build = accel.new Build(s, false, quads, 0, false);
                var blas = fr.actors.fit(build);
                build.record(gCmd, blas, fr.dynamic.address);
                fr.add(blas, fr.dynamic.address, 0, 1 | WaterPass.STATIC_MASK, -cameraX(f, .02f), 0, 0);
                fr.uploadScene(gCmd);
                Accel.uploadsReady(gCmd);
                Accel.bottomReady(gCmd);
                var tlas = accel.rebuild(gCmd, fr.tlas, true, fr.count(), fr.instances.address);
                Accel.topReady(gCmd);
                boolean reset = (f == 0);
                kernels.record(gCmd, fr, tlas, textures, image, size, (f & 1) != 0, output.image, curView, reset);
                if (fg != null) {
                    long waitPrevComp = fg.nextSlotPrevDoneSeq();
                    fg.captureWorld(gCmd, output.image, image.depthImage(), image.motionImage(), curView, prevView, reset);
                    int fgSlot = fg.lastCapturedSlot();
                    int outCount = fg.plannedOutputCount(fgMultiplier);
                    if (f >= warmup) require(outCount == fgMultiplier, "FG benchmark fell back");
                    long readySeq = fg.recordAsyncHandoff(gCmd, output.image);
                    fr.end(gCmd);
                    check(vkEndCommandBuffer(gCmd), "bench cmd end");

                    int[] imgIdx = new int[outCount];
                    long[] acq = new long[outCount];
                    long[] pres = new long[outCount];
                    long[] stageSeqs = new long[outCount];
                    for (int k = 0; k < outCount; k++) {
                        int idx = (swapCursor++) % swapCount;
                        imgIdx[k] = idx; acq[k] = acqSems[idx]; pres[k] = presSems[idx];
                    }
                    var gfxSub = VkSubmitInfo2.calloc(1, s).sType$Default();
                    if (waitPrevComp > 0L) {
                        gfxSub.pWaitSemaphoreInfos(VkSemaphoreSubmitInfo.calloc(1, s).sType$Default()
                                .semaphore(fg.computeDoneSemaphore()).value(waitPrevComp)
                                .stageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR));
                    }
                    gfxSub.pCommandBufferInfos(VkCommandBufferSubmitInfo.calloc(1, s).sType$Default().commandBuffer(gCmd));
                    var sigs = VkSemaphoreSubmitInfo.calloc(1 + outCount, s);
                    sigs.get(0).sType$Default().semaphore(fg.graphicsReadySemaphore()).value(readySeq)
                            .stageMask(VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR);
                    for (int k = 0; k < outCount; k++) {
                        sigs.get(1 + k).sType$Default().semaphore(acq[k]).value(0L)
                                .stageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
                    }
                    gfxSub.pSignalSemaphoreInfos(sigs);
                    check(vkQueueSubmit2KHR(q, gfxSub, gfxFences[rSlot]), "bench gfx submit");

                    int produced = fg.submitAsyncCompute(fgSlot, readySeq, swapImgs, swapViews, true,
                            VK_FORMAT_B8G8R8A8_UNORM, w, h, imgIdx, acq, presSems, outCount, stageSeqs, 0L);
                    require(produced == outCount - 1, "Frame generation failed during benchmark");
                    if (outCount > 1) {
                        pacer.enqueue(1L, imgIdx, pres, fg.presentReadySem, stageSeqs, 0L, outCount, produced, false);
                    }
                    var drainSub = VkSubmitInfo2.calloc(1, s).sType$Default();
                    var pWaits = VkSemaphoreSubmitInfo.calloc(outCount, s);
                    for (int k = 0; k < outCount; k++) {
                        pWaits.get(k).sType$Default().semaphore(pres[k]).value(0L)
                                .stageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
                    }
                    drainSub.pWaitSemaphoreInfos(pWaits);
                    check(vkQueueSubmit2KHR(compQ, drainSub, VK_NULL_HANDLE), "bench consume pres");
                } else {
                    fr.end(gCmd);
                    check(vkEndCommandBuffer(gCmd), "bench fg-off cmd end");
                    check(vkQueueSubmit(q, VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(gCmd.address())), gfxFences[rSlot]), "bench fg-off submit");
                }
                prevView = curView;
            }
            try (var s = MemoryStack.stackPush()) {
                check(vkWaitForFences(d, s.longs(gfxFences[0], gfxFences[1]), true, 30_000_000_000L), "bench final wait");
            }
            if (fg != null) fg.drainAsyncCompute();
            double totalMs = (System.nanoTime() - tStart) / 1e6;
            if (pacer != null) {
                pacer.flushAndWait();
                require(fg.active() && presentTimestamps.size() == measured * fgMultiplier, "Incomplete FG benchmark");
            }
            require(image.upscaler == null || image.upscaler.active(), "Inactive benchmark upscaler");
            double avgRealMs = totalMs / measured;
            int mult = useFg ? fgMultiplier : 1;
            String paceInfo = "";
            if (useFg && presentTimestamps.size() >= 8) {
                // Skip last batch (expedited by flushAndWait) when measuring steady-state pacing spacing
                int end = Math.max(2, presentTimestamps.size() - mult);
                double[] gaps = new double[end - 1];
                for (int i = 1; i < end; i++) gaps[i - 1] = (presentTimestamps.get(i) - presentTimestamps.get(i - 1)) / 1e6;
                Arrays.sort(gaps);
                double median = gaps[gaps.length / 2];
                double p95 = gaps[(int) (gaps.length * 0.95)];
                paceInfo = String.format(Locale.ROOT, " | %d mock presents, gap P50 %.2f ms P95 %.2f ms",
                        presentTimestamps.size(), median, p95);
            }
            System.out.printf(Locale.ROOT, "  OFFSCREEN %dx%d -> %dx%d %s | FG=%s %dx | %d real frames, %.2f ms (%.1f FPS)%s%n",
                    size.width(), size.height(), w, h, image.mode(), fgBackend.label, mult,
                    measured, avgRealMs, 1000.0 / avgRealMs, paceInfo);
        } finally {
            try (var s = MemoryStack.stackPush()) {
                var pFence = s.callocLong(1);
                check(vkCreateFence(d, VkFenceCreateInfo.calloc(s).sType$Default(), null, pFence), "bench cleanup fence");
                check(vkQueueSubmit(q, VkSubmitInfo.calloc(1, s).sType$Default(), pFence.get(0)), "bench cleanup drain");
                check(vkWaitForFences(d, pFence, true, 10_000_000_000L), "bench cleanup wait");
                check(vkResetFences(d, pFence), "bench cleanup reset");
                check(vkQueueSubmit(compQ, VkSubmitInfo.calloc(1, s).sType$Default(), pFence.get(0)), "bench cleanup comp drain");
                check(vkWaitForFences(d, pFence, true, 10_000_000_000L), "bench cleanup comp wait");
                vkDestroyFence(d, pFence.get(0), null);
            }
            for (int i = 0; i < 2; i++) if (gfxFences[i] != 0) vkDestroyFence(d, gfxFences[i], null);
            for (int i = 0; i < swapCount; i++) {
                if (acqSems[i] != 0) vkDestroySemaphore(d, acqSems[i], null);
                if (presSems[i] != 0) vkDestroySemaphore(d, presSems[i], null);
                if (mockSwap[i] != null) mockSwap[i].close();
            }
            if (gfxPool != 0) vkDestroyCommandPool(d, gfxPool, null);
        }
    }

    private static boolean fullImage() {
        return integrated || stages || ao || gi || restir || tiles || shore || vanillaWater || glare || dof || quality || grass || lamp || lighting || lod || weather || atmosphere || orbit || denoise || nrd || water || ice || storm || lightning || caustics || volumetric || heat || portal;
    }

    private static boolean deviceSupportsExtension(VkPhysicalDevice pd, String ext) {
        try (var s = MemoryStack.stackPush()) {
            var count = s.ints(0);
            vkEnumerateDeviceExtensionProperties(pd, (ByteBuffer) null, count, null);
            try (var props = VkExtensionProperties.calloc(count.get(0))) {
                vkEnumerateDeviceExtensionProperties(pd, (ByteBuffer) null, count, props);
                for (int i = 0; i < count.get(0); i++) {
                    if (ext.equals(props.get(i).extensionNameString())) return true;
                }
            }
            return false;
        }
    }

    private static void device(VkInstance instance, VkPhysicalDevice physical, boolean sr, int w, int h, int frames) throws Exception {
        try (var s = MemoryStack.stackPush()) {
            var count = s.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null);
            var queues = VkQueueFamilyProperties.calloc(count.get(0), s);
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, queues);
            int family = -1, compFamily = -1;
            for (int i = 0; i < queues.remaining(); i++) {
                int flags = queues.get(i).queueFlags();
                if (family < 0 && (flags & 3) == 3) family = i;
                else if (compFamily < 0 && (flags & 3) == 2) compFamily = i;
            }
            require(family >= 0, "No compute queue");
            var root = VkPhysicalDeviceFeatures2.calloc(s).sType$Default();
            var names = new LinkedHashSet<String>();
            List<FeatureSet> requested = new ArrayList<>();
            requested.add(Features.rayQueries());
            if (pipelines && deviceSupportsExtension(physical, "VK_EXT_pipeline_creation_cache_control")) {
                var control = VkPhysicalDevicePipelineCreationCacheControlFeaturesEXT.calloc(s).sType$Default();
                vkGetPhysicalDeviceFeatures2(physical, VkPhysicalDeviceFeatures2.calloc(s).sType$Default().pNext(control));
                if (control.pipelineCreationCacheControl()) requested.add(Features.pipelineCacheControl());
            }
            if (nrd || (restir || gi || ao || stages) && DirectProbe.testNrd()) requested.add(Features.nrd());
            boolean usesFsr = upscalerBackend == Upscaler.Backend.FSR || fgBackend == FrameGen.Backend.FSR_FG || fgBench;
            if (usesFsr) requested.add(Features.fsr());
            if (sr || fgBackend == FrameGen.Backend.DLSS_FG) {
                if (upscalerBackend == Upscaler.Backend.DLSS || upscalerBackend == Upscaler.Backend.DLSS_RR
                        || allPresets || fgBackend == FrameGen.Backend.DLSS_FG) {
                    requested.add(Features.dlss());
                }
            }
            if (fgBackend == FrameGen.Backend.DLSS_FG) requested.add(Features.dlssFg());
            boolean reflexExts = deviceSupportsExtension(physical, "VK_NV_low_latency2")
                    && deviceSupportsExtension(physical, "VK_KHR_present_id");
            if (reflexExts) requested.add(Features.reflex());
            if (usesFsr && deviceSupportsExtension(physical, "VK_KHR_compute_shader_derivatives")
                    && deviceSupportsExtension(physical, "VK_EXT_subgroup_size_control")) {
                requested.add(Features.fsr4());
            }
            for (var set : requested) {
                names.addAll(set.extensions());
                for (var feature : set.features()) feature.set(root, true, s);
            }
            // Mirror RenderPearl. The simulated surface still uses PRESENT_SRC_KHR and timeline sync.
            if (reflexExts || fgBackend != FrameGen.Backend.OFF) {
                names.add("VK_KHR_swapchain");
                new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "timelineSemaphore").set(root, true, s);
            }
            names.add("VK_KHR_synchronization2");
            var sync = VkPhysicalDeviceSynchronization2Features.calloc(s).sType$Default().synchronization2(true);
            sync.pNext(root.pNext());
            var exts = s.mallocPointer(names.size());
            names.forEach(n -> exts.put(s.UTF8(n))); exts.flip();
            boolean hasComp = compFamily >= 0 && compFamily != family;
            var qci = VkDeviceQueueCreateInfo.calloc(hasComp ? 2 : 1, s);
            qci.get(0).sType$Default().queueFamilyIndex(family).pQueuePriorities(s.floats(1.0f));
            if (hasComp) {
                qci.get(1).sType$Default().queueFamilyIndex(compFamily).pQueuePriorities(s.floats(1.0f));
            }
            var create = VkDeviceCreateInfo.calloc(s).sType$Default().pNext(sync.address()).pEnabledFeatures(root.features())
                    .ppEnabledExtensionNames(exts).pQueueCreateInfos(qci);
            var handle = s.mallocPointer(1);
            check(vkCreateDevice(physical, create, null, handle), "logical device");
            var d = new VkDevice(handle.get(0), physical, create);
            long pool = 0;
            try {
                vkGetDeviceQueue(d, family, 0, handle);
                var queue = new VkQueue(handle.get(0), d);
                VkQueue compQueue = null;
                if (hasComp) {
                    vkGetDeviceQueue(d, compFamily, 0, handle);
                    compQueue = new VkQueue(handle.get(0), d);
                }
                if (reflexExts) {
                    require(Reflex.isDeviceSupported(d), "VK_NV_low_latency2 + VK_KHR_present_id capability detection failed");
                    if (compQueue != null) {
                        try (var ns = MemoryStack.stackPush()) {
                            var oob = VkOutOfBandQueueTypeInfoNV.calloc(ns).sType$Default()
                                    .queueType(org.lwjgl.vulkan.NVLowLatency2.VK_OUT_OF_BAND_QUEUE_TYPE_RENDER_NV);
                            org.lwjgl.vulkan.NVLowLatency2.vkQueueNotifyOutOfBandNV(compQueue, oob);
                        }
                    }
                    System.out.println("  NVIDIA Reflex (VK_NV_low_latency2 + VK_KHR_present_id) verified on device"
                            + (compQueue != null ? " + out-of-band compute queue" : ""));
                }
                var out = s.callocLong(1);
                check(vkCreateCommandPool(d, VkCommandPoolCreateInfo.calloc(s).sType$Default()
                        .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT), null, out), "pool");
                pool = out.get(0);
                check(vkAllocateCommandBuffers(d, VkCommandBufferAllocateInfo.calloc(s).sType$Default()
                        .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandPool(pool).commandBufferCount(1), handle), "cmd");
                var cmd = new VkCommandBuffer(handle.get(0), d);
                if (pipelines) {
                    int graphicsFamily = family;
                    PipelineProbe.run(d, () -> render(d, graphicsFamily, queue, -1, null, cmd,
                            LodProbe.W, LodProbe.H, false, PipelineProbe.FRAMES));
                } else if (allPresets) {
                    for (var preset : Reconstruction.values()) {
                        mode = preset;
                        upscalerBackend = preset == Reconstruction.NATIVE ? Upscaler.Backend.NATIVE : Upscaler.Backend.DLSS;
                        render(d, family, queue, compFamily, compQueue, cmd, 960, 540, preset != Reconstruction.NATIVE, 1);
                    }
                } else if (fgBench) {
                    require(compQueue != null && compFamily != family, "Benchmark requires an async compute queue");
                    System.out.println("OFFSCREEN uses a mock swapchain. No display FPS or end-to-end latency is measured.");
                    for (var backend : List.of(Upscaler.Backend.DLSS_RR, Upscaler.Backend.DLSS,
                            Upscaler.Backend.FSR, Upscaler.Backend.NATIVE)) {
                        upscalerBackend = backend;
                        mode = backend == Upscaler.Backend.NATIVE ? Reconstruction.NATIVE : Reconstruction.PERFORMANCE;
                        int last = switch (backend) {
                            case DLSS_RR -> 4;
                            case FSR -> 2;
                            default -> 1;
                        };
                        for (int multiplier = 1; multiplier <= last; multiplier++) {
                            fgMultiplier = multiplier;
                            fgBackend = multiplier == 1 ? FrameGen.Backend.OFF
                                    : backend == Upscaler.Backend.FSR ? FrameGen.Backend.FSR_FG : FrameGen.Backend.DLSS_FG;
                            benchAsyncFg(d, family, queue, compFamily, compQueue, W, H, 24, 144);
                        }
                    }
                } else render(d, family, queue, compFamily, compQueue, cmd, w, h, sr, frames);
            } finally {
                retired.forEach(Runnable::run); retired.clear();
                if (pool != 0) vkDestroyCommandPool(d, pool, null);
                Pipelines.shutdown();
                vkDestroyDevice(d, null);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Set<String> validCases = Set.of(
                "progressive", "native-tiles", "shore", "small", "pipelines", "dlss", "dlss-rr", "fsr", "dlss-fg", "dlss-mfg3", "dlss-mfg", "fsr-fg", "fg-bench", "download-libs",
                "4k", "quality", "native-quality", "native-dlss-fg", "native-fsr-fg", "ultra-quality", "presets",
                "grass", "lamp", "lighting", "lod", "weather", "water", "caustics", "dlss-caustics", "fsr-caustics", "atmosphere", "dlss-atmosphere",
                "block-clouds", "vanilla-water", "orbit", "dlss-orbit", "rr-orbit", "fsr-orbit",
                "heat", "dlss-heat", "rr-heat", "fsr-heat", "emission", "portal", "labpbr", "mirrors", "integrated",
                "volumetric", "dlss-volumetric", "dlaa-volumetric", "ultra-volumetric", "fsr-volumetric",
                "denoise", "dlss-denoise", "ice", "dlss-ice",
                "nrd", "dlss-nrd", "fsr-nrd", "rr-nrd",
                "restir-di", "restir-gi", "restir-gi-edge", "rtao", "dlss-rtao",
                "native-stages", "dlss-stages", "rr-stages", "fsr-stages",
                "exposure", "dlss-exposure", "dlaa-exposure", "rr-exposure", "fsr-exposure",
                "glare", "dlss-glare", "rr-glare", "fsr-glare",
                "dof", "native-hd-dof", "dlss-dof", "rr-dof", "fsr-dof",
                "storm", "dlss-storm", "ultra-storm", "rr-storm", "rr-ultra-storm", "fsr-storm",
                "lightning", "dlss-lightning", "ultra-lightning", "rr-lightning", "fsr-lightning");
        if (args.length != 1 || !validCases.contains(args[0]))
            throw new IllegalArgumentException(String.join(" | ", validCases));

        String c = args[0];
        if (c.equals("download-libs")) {
            Path dir = RuntimeLibraries.directory(null);
            for (var pack : RuntimeLibraries.Pack.values()) {
                System.out.println("Downloading pack " + pack + " -> " + dir);
                RuntimeLibraries.downloadPackSync(pack, 0, dir, true);
                require(RuntimeLibraries.isInstalled(pack, dir), "Pack failed verification: " + pack);
            }
            System.out.println("ALL RUNTIME LIBRARIES DOWNLOADED AND VERIFIED in " + dir);
            return;
        }

        tiles = c.equals("native-tiles");
        shore = c.equals("shore");
        vanillaWater = c.equals("vanilla-water");
        progressive = c.equals("progressive");
        glare = c.endsWith("glare");
        dof = c.endsWith("dof");
        ice = c.equals("ice") || c.equals("dlss-ice");
        water = c.equals("water");
        caustics = c.endsWith("caustics");
        heat = c.endsWith("heat");
        emission = c.equals("emission");
        labPbr = c.equals("labpbr");
        integrated = c.equals("integrated");
        mirrors = c.equals("mirrors");
        portal = c.equals("portal");
        volumetric = c.endsWith("volumetric");
        denoise = c.endsWith("denoise");
        nrd = c.endsWith("nrd");
        restir = c.equals("restir-di");
        ao = c.endsWith("rtao");
        stages = c.endsWith("stages");
        giEdge = c.equals("restir-gi-edge");
        gi = giEdge || c.equals("restir-gi");
        blockClouds = c.equals("block-clouds");
        atmosphere = blockClouds || c.endsWith("atmosphere");
        orbit = c.endsWith("orbit");
        weather = c.equals("weather");
        storm = c.endsWith("storm");
        lightning = c.endsWith("lightning");
        exposure = c.endsWith("exposure");
        lighting = c.equals("lighting");
        lod = c.equals("lod");
        grass = c.equals("grass");
        lamp = c.equals("lamp");
        pipelines = c.equals("pipelines");
        quality = c.endsWith("quality");
        allPresets = c.equals("presets");
        fgBench = c.equals("fg-bench");

        boolean sr = !progressive && !shore && !c.equals("glare") && !weather && !lighting && !lod && !grass && !lamp && !water && !emission && !portal && !labPbr && !mirrors && !integrated
                && !c.equals("small") && !c.equals("dof") && !vanillaWater && !pipelines && !c.startsWith("native-")
                && !c.equals("heat") && !c.equals("volumetric") && !c.equals("caustics") && !c.equals("storm") && !c.equals("lightning") && !c.equals("exposure")
                && !c.equals("orbit") && !blockClouds && !c.equals("atmosphere") && !c.equals("denoise") && !c.equals("nrd") && !restir && !gi && !c.equals("ice") && !c.equals("rtao");
        boolean full = c.equals("4k");

        switch (c) {
            case "dlss-nrd", "dlss-rtao", "dlss-stages" -> { upscalerBackend = Upscaler.Backend.DLSS; mode = Reconstruction.QUALITY; }
            case "fsr-nrd", "fsr-stages" -> { upscalerBackend = Upscaler.Backend.FSR; mode = Reconstruction.QUALITY; }
            case "rr-nrd", "rr-stages" -> { upscalerBackend = Upscaler.Backend.DLSS_RR; mode = Reconstruction.QUALITY; }
            case "dlss-rr", "rr-orbit", "rr-heat", "rr-storm", "rr-lightning", "rr-exposure", "rr-glare", "rr-dof" -> { upscalerBackend = Upscaler.Backend.DLSS_RR; mode = Reconstruction.QUALITY; }
            case "rr-ultra-storm" -> { upscalerBackend = Upscaler.Backend.DLSS_RR; mode = Reconstruction.ULTRA_PERFORMANCE; }
            case "dlss-orbit", "dlss-heat", "dlss-exposure", "dlss-storm", "dlss-lightning", "dlss-caustics", "dlss-volumetric", "dlss-glare", "dlss-dof" -> { upscalerBackend = Upscaler.Backend.DLSS; mode = Reconstruction.QUALITY; }
            case "dlaa-exposure", "dlaa-volumetric" -> { upscalerBackend = Upscaler.Backend.DLSS; mode = Reconstruction.DLAA; }
            case "fsr", "fsr-caustics", "fsr-orbit", "fsr-heat", "fsr-exposure", "fsr-storm", "fsr-lightning", "fsr-volumetric", "fsr-glare", "fsr-dof" -> { upscalerBackend = Upscaler.Backend.FSR; mode = Reconstruction.QUALITY; }
            case "native-dlss-fg", "native-fsr-fg" -> {
                upscalerBackend = Upscaler.Backend.NATIVE;
                mode = Reconstruction.NATIVE;
                fgBackend = c.equals("native-dlss-fg") ? FrameGen.Backend.DLSS_FG : FrameGen.Backend.FSR_FG;
                fgMultiplier = 2;
            }
            case "dlss-fg" -> { upscalerBackend = Upscaler.Backend.DLSS; mode = Reconstruction.QUALITY; fgBackend = FrameGen.Backend.DLSS_FG; fgMultiplier = 2; }
            case "dlss-mfg3" -> { upscalerBackend = Upscaler.Backend.DLSS_RR; mode = Reconstruction.QUALITY; fgBackend = FrameGen.Backend.DLSS_FG; fgMultiplier = 3; }
            case "dlss-mfg" -> { upscalerBackend = Upscaler.Backend.DLSS_RR; mode = Reconstruction.QUALITY; fgBackend = FrameGen.Backend.DLSS_FG; fgMultiplier = 4; }
            case "fsr-fg" -> { upscalerBackend = Upscaler.Backend.FSR; mode = Reconstruction.QUALITY; fgBackend = FrameGen.Backend.FSR_FG; fgMultiplier = 2; }
            case "fg-bench" -> { upscalerBackend = Upscaler.Backend.DLSS_RR; mode = Reconstruction.PERFORMANCE; fgBackend = FrameGen.Backend.DLSS_FG; fgMultiplier = 4; }
            case "dlss-ice" -> { upscalerBackend = Upscaler.Backend.DLSS; mode = Reconstruction.PERFORMANCE; }
            default -> {
                upscalerBackend = sr ? Upscaler.Backend.DLSS : Upscaler.Backend.NATIVE;
                mode = !sr ? Reconstruction.NATIVE
                        : (denoise || atmosphere || c.equals("quality") ? Reconstruction.QUALITY : Reconstruction.ULTRA_PERFORMANCE);
            }
        }

        boolean requireNvidia = upscalerBackend == Upscaler.Backend.DLSS || upscalerBackend == Upscaler.Backend.DLSS_RR
                || fgBackend == FrameGen.Backend.DLSS_FG || allPresets;
        try (var s = MemoryStack.stackPush()) {
            var app = VkApplicationInfo.calloc(s).sType$Default().apiVersion(VK_API_VERSION_1_2).pApplicationName(s.UTF8("VoxLumen GPU check"));
            var ci = VkInstanceCreateInfo.calloc(s).sType$Default().pApplicationInfo(app);
            ci.ppEnabledExtensionNames(s.pointers(s.UTF8("VK_KHR_get_physical_device_properties2"),
                    s.UTF8("VK_KHR_surface"), s.UTF8("VK_EXT_debug_utils")));
            if (VALIDATE) ci.ppEnabledLayerNames(s.pointers(s.UTF8("VK_LAYER_KHRONOS_validation")));
            var inst = s.callocPointer(1);
            check(vkCreateInstance(ci, null, inst), "instance");
            var instance = new VkInstance(inst.get(0), ci);
            var cb = VkDebugUtilsMessengerCallbackEXT.create((severity, type, ptr, user) -> {
                if ((severity & VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) != 0) errors++;
                System.err.println("VULKAN " + VkDebugUtilsMessengerCallbackDataEXT.create(ptr).pMessageString());
                return VK_FALSE;
            });
            long messenger = 0;
            try {
                var di = VkDebugUtilsMessengerCreateInfoEXT.calloc(s).sType$Default().pfnUserCallback(cb)
                        .messageSeverity(VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT)
                        .messageType(VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT);
                var debug = s.callocLong(1);
                check(vkCreateDebugUtilsMessengerEXT(instance, di, null, debug), "validation callback");
                messenger = debug.get(0);
                var count = s.ints(0);
                check(vkEnumeratePhysicalDevices(instance, count, null), "adapters");
                var list = s.callocPointer(count.get(0));
                check(vkEnumeratePhysicalDevices(instance, count, list), "enumerate");
                VkPhysicalDevice selected = null;
                for (int i = 0; i < count.get(0); i++) {
                    var pd = new VkPhysicalDevice(list.get(i), instance);
                    var props = VkPhysicalDeviceProperties.calloc(s);
                    vkGetPhysicalDeviceProperties(pd, props);
                    if ((!requireNvidia || props.vendorID() == 0x10de) && props.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
                        selected = pd;
                        System.out.println("GPU " + props.deviceNameString() + " | validation=" + VALIDATE);
                        break;
                    }
                }
                require(selected != null, requireNvidia ? "No NVIDIA discrete GPU" : "No discrete Vulkan GPU");
                if (water) device(instance, selected, false, 333, 191, WaterProbe.FRAMES);
                else if (tiles) device(instance, selected, false, TileProbe.W, TileProbe.H, TileProbe.FRAMES);
                else if (shore) device(instance, selected, false, ShoreProbe.W, ShoreProbe.H, ShoreProbe.FRAMES);
                else if (vanillaWater) device(instance,selected,false,AtmosphereProbe.W,AtmosphereProbe.H,VanillaWaterProbe.FRAMES);
                else if (emission) device(instance, selected, false, 384, 216, EmissionProbe.EYES + 1);
                else if (labPbr) device(instance, selected, false, 384, 216, LabPbrProbe.FRAMES);
                else if (integrated) device(instance, selected, false, StormProbe.W, StormProbe.H, IntegratedProbe.FRAMES);
                else if (mirrors) device(instance, selected, false, 384, 216, MirrorProbe.FRAMES);
                else if (progressive) device(instance, selected, false, ProgressiveProbe.W, ProgressiveProbe.H, ProgressiveProbe.FRAMES);
                else if (glare) device(instance, selected, sr, sr ? 960 : GlareProbe.W, sr ? 540 : GlareProbe.H, GlareProbe.FRAMES);
                else if (c.equals("native-hd-dof")) device(instance, selected, false, 1920, 1080, 6);
                else if (dof) device(instance, selected, sr, sr ? 960 : 959, sr ? 540 : 539, DofProbe.FRAMES);
                else if (heat) device(instance, selected, sr, StormProbe.W, StormProbe.H, HeatProbe.FRAMES);
                else if (portal) device(instance, selected, false, StormProbe.W, StormProbe.H, PortalProbe.FRAMES);
                else if (volumetric) device(instance, selected, sr, StormProbe.W, StormProbe.H, VolumeProbe.FRAMES);
                else if (caustics) device(instance, selected, sr, StormProbe.W, StormProbe.H, CausticProbe.FRAMES);
                else if (storm) device(instance, selected, sr, StormProbe.W, StormProbe.H, StormProbe.FRAMES);
                else if (lightning) device(instance, selected, sr, StormProbe.W, StormProbe.H, LightningProbe.FRAMES);
                else if (exposure) device(instance, selected, sr, sr ? 960 : 383, sr ? 540 : 215, ExposureProbe.FRAMES);
                else if (ice) device(instance, selected, sr, IceProbe.W, IceProbe.H, IceProbe.FRAMES);
                else if (denoise) device(instance, selected, sr, DenoiseProbe.W, DenoiseProbe.H, DenoiseProbe.FRAMES);
                else if (nrd) device(instance, selected, sr, DenoiseProbe.W, DenoiseProbe.H, NrdProbe.FRAMES);
                else if (restir) device(instance, selected, false, DirectProbe.W, DirectProbe.H, DirectProbe.FRAMES);
                else if (ao) device(instance, selected, sr, StormProbe.W, StormProbe.H, AoProbe.FRAMES);
                else if (stages) device(instance, selected, sr, StormProbe.W, StormProbe.H, StageDebugProbe.frames(upscalerBackend));
                else if (giEdge) device(instance, selected, false, IndirectProbe.W+2, IndirectProbe.H+2, IndirectProbe.EDGE_FRAMES);
                else if (gi) device(instance, selected, false, IndirectProbe.W, IndirectProbe.H, IndirectProbe.FRAMES);
                else if (orbit) device(instance, selected, sr, OrbitProbe.W, OrbitProbe.H, OrbitProbe.FRAMES);
                else if (lod) device(instance, selected, sr, LodProbe.W, LodProbe.H, LodProbe.FRAMES);
                else if (atmosphere) device(instance, selected, sr, AtmosphereProbe.W, AtmosphereProbe.H,
                        blockClouds ? BlockCloudProbe.FRAMES : sr ? AtmosphereProbe.GRADING_FRAMES : AtmosphereProbe.FRAMES);
                else {
                    int frames = weather ? WeatherProbe.FRAMES : lighting ? LightingProbe.FRAMES : quality ? QualityScene.FRAMES
                            : fgBackend != FrameGen.Backend.OFF ? 14 : (sr || lamp ? 2 : 1);
                    boolean hd = sr || fgBackend != FrameGen.Backend.OFF;
                    device(instance, selected, sr, quality ? QualityScene.W : full ? W : hd ? 1920 : 384,
                            quality ? QualityScene.H : full ? H : hd ? 1080 : 216, frames);
                }
            } finally {
                if (messenger != 0) vkDestroyDebugUtilsMessengerEXT(instance, messenger, null);
                cb.free();
                vkDestroyInstance(instance, null);
            }
            require(errors == 0, "Validation errors " + errors);
            System.out.println("GPU smoke PASS (" + c + ") | Vulkan callback errors=" + errors);
        }
    }
}
