package dev.voxlumen;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.lang.Math;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

/** CPU and native struct tests only. No game bootstrap, VkInstance, VkDevice, driver calls or presentation. */
public final class Checks {
    private static int n;
    private static void check(boolean condition, String message) {
        n++;
        if (!condition) throw new AssertionError(message);
    }
    static void expectFailure(Runnable op) {
        try { op.run(); throw new AssertionError("Expected input rejection"); }
        catch (IllegalArgumentException | IllegalStateException ok) { n++; }
    }
    public static void main(String[] args) throws Exception {
        System.out.println("Offline Mixin transform (class files only)");
        int transformed = TransformChecks.run();
        check(transformed >= 18, "Missing client hooks");
        testVersions();
        ArtifactChecks.run();
        testAtlas();
        LabPbrChecks.run();
        testPacking();
        testAllocator();
        testFixedSizes();
        MenuChecks.run();
        FlashbackChecks.run();
        SodiumTerrainChecks.run();
        DistantHorizonsChecks.run();
        SeedGenVulkaniteChecks.run();
        SgMaterialsChecks.run();
        SgHeightChecks.run();
        DistantFacesChecks.run();
        SgFaceChecks.run();
        DhHeightChecks.run();
        testIndigoStream();
        TerrainProbe.checkCpu();
        WaterChecks.run();
        testStatistics();
        testFeatures();
        testDescriptorLimits();
        testUploadMemory();
        testPipelineCache();
        testLoadingSplash();
        testBuildInfo();
        testLightSet();
        testLightGrid();
        TorchCoverageChecks.run();
        testStateLights();
        testPortalLights();
        testView();
        testCloudHistory();
        testOrbit();
        testNativeTiles();
        testSkyOcclusion();
        testAirPrimary();
        testProgressiveHistory();
        testVolumes();
        testWeather();
        LightningChecks.run();
        testRuntimeLibraries();
        testFrameGenPacer();
        testCameraMatrices();
        testShaders();
        MockRecorder.run();
        System.out.println("PASS: " + transformed + " transformed client classes, " + n + " offline assertions.");
    }
    private static void testLoadingSplash() {
        check(LoadingSplash.motion(0) == 0 && LoadingSplash.motion(3000) == 0,
                "Hold the centered logo for three seconds");
        float previous = 0, lastStep = 1;
        for (int ms = 3100; ms <= 4600; ms += 100) {
            float position = LoadingSplash.motion(ms);
            float step = position - previous;
            check(step > 0 && step < lastStep, "The logo must slow down all the way to its final position");
            previous = position;
            lastStep = step;
        }
        check(previous == 1 && LoadingSplash.motion(6000) == 1, "The logo stays on the left");
        check(LoadingSplash.lettering(4100) == 0 && LoadingSplash.lettering(4500) == .5f
                && LoadingSplash.lettering(4900) == 1, "Wordmark fade-in");
    }
    private static void testPipelineCache() {
        check(!Pipelines.pending() && !Pipelines.compiling() && Pipelines.prepared()==0, "No startup gate without a Vulkan worker");
        try (var stack=MemoryStack.stackPush()) {
            var device=VkPhysicalDeviceProperties.calloc(stack);
            device.pipelineCacheUUID().put(0,(byte)17);
            byte[] shaders=new byte[32], other=new byte[32];
            other[5]=1;
            byte[] data=ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(VkPipelineCacheHeaderVersionOne.SIZEOF).putInt(VK10.VK_PIPELINE_CACHE_HEADER_VERSION_ONE)
                    .putInt(device.vendorID()).putInt(device.deviceID()).put(device.pipelineCacheUUID()).putInt(101).array();
            byte[] file=Pipelines.encode(data,shaders);
            check(Arrays.equals(Pipelines.decode(file,shaders,device),data),"Pipeline cache round trip");
            check(Pipelines.decode(file,other,device)==null,"Do not seed a new shader set with old pipelines");
            check(Pipelines.decode(Arrays.copyOf(file,file.length-1),shaders,device)==null
                    && Pipelines.decode(new byte[0],shaders,device)==null,"Truncated pipeline cache");
            file[file.length-1]^=1;
            check(Pipelines.decode(file,shaders,device)==null,"Damaged pipeline cache");
            for (int at : new int[]{0,4,8,12,16}) {
                data[at]^=1;
                check(Pipelines.decode(Pipelines.encode(data,shaders),shaders,device)==null,"Incompatible Vulkan cache header");
                data[at]^=1;
            }
        }
    }
    private static void testSkyOcclusion() {
        var field=new SkyOcclusion();
        var eye=new net.minecraft.world.phys.Vec3(-1442.5,17.82,-4062.5);
        check(field.locate(eye) && !field.locate(eye.add(.1,0,.1)),"Sky grid moved within a section");
        field.locate(eye);
        int center=SkyOcclusion.AREA/2;
        int[] ready=new int[SkyOcclusion.AREA];
        int bit=1<<SkyOcclusion.RADIUS;
        field.solid[center]=3*bit;
        field.lowest[center]=68;
        field.mark(ready,-1456,16,-4064);
        field.mark(ready,-1456,16+512,-4064);
        field.mark(ready,-1456-16*SkyOcclusion.SIDE,32,-4064);
        check(ready[center]==bit,"Out-of-grid section wrapped onto the roof");
        var data=ByteBuffer.allocate(Frame.SCENE_BYTES).order(ByteOrder.nativeOrder());
        int start=Frame.SCENE_BYTES-SkyOcclusion.BYTES;
        data.position(start);
        field.append(data,ready);
        int col=start+16*(center+1);
        check(data.position()==Frame.SCENE_BYTES && data.getFloat(SkyOcclusion.INDEX)==1+(start-Frame.HEADER)/16 &&
                data.getInt(col)==bit*2 && data.getFloat(col+4)==68-field.y*16,"Roof occupancy packing");
        check(Math.abs(data.getFloat(start)-data.getFloat(start+8)-12)<.001 &&
                field.locate(eye.add(-16,0,0)),"Negative coordinates or grid crossing");
        field.locate(eye);
        int vanilla=Frame.VANILLA_FIRE | Frame.VANILLA_LAVA;
        java.util.Arrays.fill(field.lowest,64);
        check(!LayeredReflections.sheltered(null,vanilla,0) && !LayeredReflections.sheltered(field,vanilla,0),
                "Require an active roof grid");
        field.active=true;
        check(LayeredReflections.sheltered(field,vanilla,0) && !LayeredReflections.sheltered(field,vanilla,1) &&
                !LayeredReflections.sheltered(field,Frame.VANILLA_FIRE,0) &&
                !LayeredReflections.sheltered(field,Frame.VANILLA_LAVA,0),"Keep lightning and procedural fire on the full path");
        field.eyeSky=1;
        check(!field.deepCover(),"Light at the camera");
        field.eyeSky=0;
        int edge=center-2*SkyOcclusion.SIDE+2;
        field.lowest[edge]=63;
        check(!field.deepCover(),"Nearby shaft at the edge of the roof");
        field.lowest[edge]=Integer.MAX_VALUE;
        check(!field.deepCover(),"Missing corner cannot establish cover");
        field.locate(eye.add(0,-64,0));
        field.lowest[edge]=0;
        check(field.deepCover(),"Roof at negative eye elevation");
    }
    private static void testNativeTiles() {
        var scene=ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        var plan=new NativeTiles();
        scene.putFloat(108,1).putInt(144,3840).putInt(148,2160).putInt(152,3840).putInt(156,2160)
                .putInt(Frame.PATH_DEPTH_OFFSET,2);
        int source=2|(1<<8);
        for(int i=0;i<5;i++){
            scene.putInt(Frame.FLAGS_OFFSET,source);
            plan.plan(scene,Integer.MAX_VALUE);
            int expected=i<2?0:i==2?NativeTiles.SEED:NativeTiles.REUSE;
            check(scene.getInt(Frame.FLAGS_OFFSET)==(source|expected|NativeTiles.TRACK),"Native warmup "+i);
        }
        scene.putInt(Frame.FLAGS_OFFSET,source).putFloat(96,.00001f);
        plan.plan(scene,Integer.MAX_VALUE);
        check((scene.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)==0,"Moving camera cannot inherit tiles");
        scene.putFloat(96,0);
        for(int offset:new int[]{0,12,176,192,Frame.SUN_OFFSET+12,Frame.SKY_OFFSET,Frame.WEATHER_OFFSET,
                Frame.WEATHER_OFFSET+12,Weather.COLUMNS,Frame.WATER_OFFSET,Frame.AO,Frame.AO+4,Volumetrics.GRID+12,
                Frame.VIEW_BYTES-4,Frame.VIEW_BYTES,Frame.SUN_OFFSET,Lightning.COUNT}){
            for(int i=0;i<4;i++){
                scene.putInt(Frame.FLAGS_OFFSET,source);
                plan.plan(scene,Integer.MAX_VALUE);
            }
            check((scene.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)!=0,"Warm before "+offset);
            scene.putInt(Frame.FLAGS_OFFSET,source);
            if(offset==Lightning.COUNT || offset==Frame.WATER_OFFSET)scene.putInt(offset,4);
            else scene.putFloat(offset,1);
            plan.plan(scene,Integer.MAX_VALUE);
            check((scene.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)==0,"Invalidate changed scene field "+offset);
        }
        scene.putInt(Lightning.COUNT,0);
        for(int i=0;i<5;i++){
            scene.putInt(Frame.FLAGS_OFFSET,source).putFloat(92,i==0?1:0);
            scene.putInt(172,i==1?CameraMedium.WATER.ordinal():0);
            if(i==2)scene.putInt(Frame.FLAGS_OFFSET,source|View.RR_MODE_BIT);
            if(i==3)scene.putInt(Frame.FLAGS_OFFSET,1|(1<<8));
            plan.plan(scene,i==4?128<<20:Integer.MAX_VALUE);
            check((scene.getInt(Frame.FLAGS_OFFSET)&NativeTiles.TRACK)==0,"Full-rate fallback "+i);
        }
        int cloud=Frame.VIEW_BYTES-64;
        source=2|(2<<8);
        scene.putInt(Frame.FLAGS_OFFSET,source).putFloat(28,.675f).putFloat(cloud,255.99995f)
                .putFloat(cloud+8,64).putFloat(cloud+16,700).putFloat(cloud+20,440)
                .putFloat(cloud+32,1f/420).putFloat(cloud+40,704)
                .putFloat(Frame.HIGH_CLOUD,63.99998f).putFloat(Frame.HIGH_CLOUD+12,.5f)
                .putFloat(Frame.HIGH_CLOUD+16,2580).putFloat(Frame.HIGH_CLOUD+20,380);
        for(int i=0;i<4;i++)plan.plan(scene,Integer.MAX_VALUE);
        plan.plan(scene.putFloat(cloud,.00002f).putFloat(Frame.HIGH_CLOUD,.00002f)
                .putFloat(Frame.ORBIT,.00005f).putFloat(Frame.ORBIT+4,.00002f).putFloat(Frame.ORBIT+8,.00001f)
                .putFloat(Frame.WEATHER_OFFSET+8,1),Integer.MAX_VALUE);
        check(plan.skyPeriod()==8 && (scene.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)!=0,
                "Cloud lattice seams or orbital and weather clocks invalidated a stationary 2 spp view");
        plan.plan(scene.putFloat(Frame.HIGH_CLOUD,.001f),Integer.MAX_VALUE);
        check(plan.skyPeriod()==1 && (scene.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)!=0,
                "Fast upper wind must refresh the sky without losing stable ground");
        plan.plan(scene.putFloat(cloud,.003f),Integer.MAX_VALUE);
        check(plan.skyPeriod()==1 && (scene.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)!=0,
                "Fast cloud motion must refresh the sky without losing stable ground");
        plan.plan(scene.putFloat(cloud,1),Integer.MAX_VALUE);
        check((scene.getInt(Frame.FLAGS_OFFSET)&NativeTiles.REUSE)==0,"Cloud time jump left stale shadows");
        for(int i=0;i<4;i++)plan.plan(scene,Integer.MAX_VALUE);
        plan.plan(scene.putInt(152,7680),Integer.MAX_VALUE);
        check(scene.getInt(Frame.FLAGS_OFFSET)==source,"Spatial fallback must not reuse smaller tile metadata");
        check(NativeTiles.metadataBytes(383,215)==32+32*48*27,"Partial tile allocation");
    }
    private static void testAirPrimary() {
        var view=ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        view.putInt(144,3840).putInt(148,2160).putInt(152,3840).putInt(156,2160);
        view.putFloat(44,160).putInt(Frame.PATH_DEPTH_OFFSET,2).putFloat(Frame.SHADOW_OFFSET+12,1);
        view.putFloat(Frame.SKY_OFFSET+12,1).putFloat(Frame.VIEW_BYTES-24,1024);
        view.putFloat(Frame.VIEW_BYTES-56,80).putFloat(Frame.VIEW_BYTES-48,700).putFloat(Frame.VIEW_BYTES-44,440);
        view.putFloat(Frame.HIGH_CLOUD+12,1).putFloat(Frame.HIGH_CLOUD+16,1650).putFloat(Frame.HIGH_CLOUD+20,140);
        int rr=View.RR_MODE_BIT|2|(1<<8);
        int nativeFlags=2|(1<<8)|NativeTiles.TRACK;
        check(Kernels.diffuseNative(view,nativeFlags) && Kernels.diffuseNative(view,nativeFlags|NativeTiles.REUSE),
                "Native split and stationary diffuse paths");
        check(!Kernels.diffuseNative(view,rr) && !Kernels.diffuseNative(view,2|(2<<8))
                && !Kernels.diffuseNative(view,1|(1<<8)) && !Kernels.diffuseNative(view,3|(1<<8)),
                "Native sampling and filter limits");
        check(Kernels.diffuseNative(view.putFloat(92,1),2|(1<<8)),"SR uses the same strong filter");
        view.putFloat(92,0);
        check(!Kernels.diffuseNative(view.putLong(Frame.MATERIALS,42),nativeFlags),"Native keeps mapped surfaces");
        view.putLong(Frame.MATERIALS,0);
        check(!Kernels.diffuseNative(view.putInt(Frame.PATH_DEPTH_OFFSET,3),nativeFlags),"Native keeps multiple bounces");
        view.putInt(Frame.PATH_DEPTH_OFFSET,2);
        for(int effect:new int[]{Frame.PROGRESSIVE,Frame.NO_ADAPTIVE,Frame.RESTIR_GI,
                DistantTerrain.ENABLED,DistantTerrain.RAY_MESH,DistantTerrain.OPAQUE})
            check(!Kernels.diffuseNative(view.putInt(Frame.EFFECTS,effect),nativeFlags),"Native bypass "+effect);
        view.putInt(Frame.EFFECTS,0);
        check(!Kernels.diffuseNative(view.putInt(Frame.HEIGHTS+12,1),nativeFlags),"Keep terrain shadows");
        view.putInt(Frame.HEIGHTS+12,0);
        check(!Kernels.diffuseNative(view.putInt(Frame.DISTANT+12,1),nativeFlags),"Keep terrain layers");
        view.putInt(Frame.DISTANT+12,0);
        check(!Kernels.diffuseNative(view.putFloat(SkyOcclusion.INDEX,1),nativeFlags),"Native keeps sky occlusion");
        view.putFloat(SkyOcclusion.INDEX,0);
        var submerged=new NativeTiles();
        view.putInt(Frame.MEDIUM_OFFSET,CameraMedium.WATER.ordinal()).putInt(Frame.FLAGS_OFFSET,nativeFlags);
        submerged.plan(view,Integer.MAX_VALUE);
        check(view.getInt(Frame.FLAGS_OFFSET)==(2|(1<<8)),"No submerged split on a camera cut");
        submerged.plan(view.putFloat(108,1),Integer.MAX_VALUE);
        check(view.getInt(Frame.FLAGS_OFFSET)==(2|(1<<8)|NativeTiles.AIR_PRIMARY),
                "Submerged primaries use a fresh queue without temporal tile reuse");
        int twoSamples=2|(2<<8);
        submerged.plan(view.putInt(Frame.FLAGS_OFFSET,twoSamples),Integer.MAX_VALUE);
        check(view.getInt(Frame.FLAGS_OFFSET)==(twoSamples|NativeTiles.AIR_PRIMARY)
                && !Kernels.diffuseNative(view,view.getInt(Frame.FLAGS_OFFSET)),
                "Submerged 2 spp split keeps the full diffuse sample count");
        for(int mode:new int[]{twoSamples|View.RR_MODE_BIT,2|(4<<8),3|(2<<8),1|(2<<8)}) {
            submerged.plan(view.putInt(Frame.FLAGS_OFFSET,mode),Integer.MAX_VALUE);
            check(view.getInt(Frame.FLAGS_OFFSET)==mode,"Submerged full primary "+mode);
        }
        view.putInt(Frame.FLAGS_OFFSET,twoSamples);
        submerged.plan(view.putLong(Frame.MATERIALS,42),Integer.MAX_VALUE);
        check(view.getInt(Frame.FLAGS_OFFSET)==twoSamples,"Submerged LabPBR must use full optics");
        view.putInt(Frame.FLAGS_OFFSET,2|(1<<8));
        view.putInt(Frame.MEDIUM_OFFSET,0).putFloat(108,0).putLong(Frame.MATERIALS,0);
        check(Kernels.diffuseRr(view,rr),"Two-bounce RR diffuse path");
        check(Kernels.opticalRr(true,false,0) && !Kernels.opticalRr(false,false,0) &&
                !Kernels.opticalRr(true,true,0) && !Kernels.opticalRr(true,false,DistantTerrain.ENABLED) &&
                !Kernels.opticalRr(true,false,DistantTerrain.RAY_MESH),"RR optical pipeline exclusions");
        int open=View.RR_MODE_BIT|2|(2<<8);
        view.putFloat(Frame.SHADOW_OFFSET,View.LOW_SUN_RADIUS);
        check(Kernels.openDiffuseRr(view,open,true) && !Kernels.openDiffuseRr(view,open,false)
                && !Kernels.openDiffuseRr(view,rr,true) && !Kernels.openDiffuseRr(view,open^3,true)
                && !Kernels.openDiffuseRr(view,open+512,true),"Only specialize exact two-sample RR settings");
        for(int[] change:new int[][]{{Frame.SHADOW_OFFSET,0},{Frame.SHADOW_OFFSET,Float.floatToIntBits(Math.nextUp(View.LOW_SUN_RADIUS))},
                {Frame.HEIGHTS+12,1},{SkyOcclusion.INDEX,Float.floatToIntBits(1)},
                {Frame.EFFECTS,DistantTerrain.ENABLED},{Frame.EFFECTS,DistantTerrain.RAY_MESH},
                {Frame.ORBIT+12,Float.floatToIntBits(1)}}) {
            int old=view.getInt(change[0]);
            check(!Kernels.openDiffuseRr(view.putInt(change[0],change[1]),open,true),"Open RR exclusion "+change[0]);
            view.putInt(change[0],old);
        }
        view.putFloat(Frame.SHADOW_OFFSET,0);
        view.putInt(Frame.FLAGS_OFFSET,rr).putFloat(92,1).putInt(Frame.WATER_OFFSET,WaterPass.WIND);
        new NativeTiles().plan(view,Integer.MAX_VALUE);
        int ocean=view.getInt(Frame.FLAGS_OFFSET);
        check((ocean&(NativeTiles.AIR_PRIMARY|NativeTiles.SHORE))==(NativeTiles.AIR_PRIMARY|NativeTiles.SHORE)
                && Kernels.diffuseRr(view,ocean),"RR shore uses the current primary interface");
        view.putInt(Frame.WATER_OFFSET+4,2).putFloat(Frame.LENS+12,3).putLong(Frame.SHADOWS+8,16);
        check(LightingWork.primaryFlags(view,ocean,true)==ocean,"Keep exposed water on the split path");
        view.putFloat(SkyOcclusion.INDEX,1);
        check(LightingWork.primaryFlags(view,ocean,false)==ocean,"Diffuse-only shadow table changed the shore path");
        check(LightingWork.primaryFlags(view,ocean,true)==rr && LightingWork.primaryFlags(view.putLong(Frame.SHADOWS+8,0),ocean,true)==ocean,
                "Only accelerate layered caves with active shadow cells, retaining RR and every sample");
        check(LightingWork.primaryFlags(view.putLong(Frame.SHADOWS+8,16).putInt(Frame.WATER_OFFSET+4,1),ocean,true)==ocean,
                "Keep single-sheet caves on the split path");
        view.putFloat(SkyOcclusion.INDEX,0).putFloat(Frame.LENS+12,0).putInt(Frame.WATER_OFFSET+4,0).putLong(Frame.SHADOWS+8,0);
        view.putFloat(Frame.WEATHER_OFFSET+12,10).putInt(PuddleMap.META,2);
        new NativeTiles().plan(view,Integer.MAX_VALUE);
        check(view.getInt(Frame.FLAGS_OFFSET)==ocean,"Rain forced a full trace on a supported RR shore");
        for (int[] diff : new int[][]{{Lightning.COUNT,1},{Frame.EFFECTS,DistantTerrain.ENABLED|DistantTerrain.RAY_MESH},
                {Frame.FLAGS_OFFSET,rr&~View.RR_MODE_BIT},{Frame.WATER_OFFSET,0},{Frame.PATH_DEPTH_OFFSET,3}}) {
            view.putInt(Frame.FLAGS_OFFSET,rr);
            int old=view.getInt(diff[0]);
            new NativeTiles().plan(view.putInt(diff[0],diff[1]),Integer.MAX_VALUE);
            check((view.getInt(Frame.FLAGS_OFFSET)&(NativeTiles.AIR_PRIMARY|NativeTiles.SHORE))==0,
                    "Unsupported wet primary "+Arrays.toString(diff));
            view.putInt(diff[0],old);
        }
        view.putFloat(Frame.WEATHER_OFFSET+12,0).putInt(PuddleMap.META,0);
        view.putFloat(92,0).putInt(Frame.WATER_OFFSET,0);
        check(!Kernels.diffuseRr(view,rr|NativeTiles.TRACK) && !Kernels.diffuseRr(view,rr|NativeTiles.REUSE) &&
                !Kernels.diffuseRr(view,rr&~View.RR_MODE_BIT),"Native path dispatch");
        check(!Kernels.diffuseRr(view.putLong(Frame.LIGHT_GRID-8,1),rr),"Entity material needs the full path");
        view.putLong(Frame.LIGHT_GRID-8,0);
        check(Kernels.diffuseRr(view.putFloat(SkyOcclusion.INDEX,1),rr),"The RR kernels support the sky grid");
        view.putFloat(SkyOcclusion.INDEX,0);
        check(!Kernels.diffuseRr(view.putInt(Frame.PATH_DEPTH_OFFSET,3),rr),"Preserve every diffuse continuation");
        view.putInt(Frame.PATH_DEPTH_OFFSET,2);
        check(!Kernels.diffuseRr(view.putInt(Frame.EFFECTS,Frame.PROGRESSIVE),rr),"Keep progressive sampling");
        view.putInt(Frame.EFFECTS,0);
        check(!Kernels.diffuseRr(view.putInt(Frame.FLAGS_OFFSET+4,CameraMedium.WATER.ordinal()),rr),"Keep submerged scheduling");
        view.putInt(Frame.FLAGS_OFFSET+4,CameraMedium.AIR.ordinal());
        var plan=new NativeTiles();
        int source=2|(1<<8);
        for(int i=0;i<5;i++) {
            view.putInt(Frame.FLAGS_OFFSET,source).putFloat(108,i==0?0:1);
            plan.plan(view,Integer.MAX_VALUE);
            int flags=view.getInt(Frame.FLAGS_OFFSET);
            boolean split=(flags&NativeTiles.AIR_PRIMARY)!=0;
            check(split==((flags&(NativeTiles.SEED|NativeTiles.REUSE))==0),"Exclusive primary queue "+i);
        }
        plan.reset();
        plan.plan(view.putInt(Frame.FLAGS_OFFSET,source).putFloat(Frame.VIEW_BYTES-4,7),Integer.MAX_VALUE);
        check((view.getInt(Frame.FLAGS_OFFSET)&NativeTiles.AIR_PRIMARY)!=0,"Sparse illumination is handled by indirect");
        var settings=new Properties();
        settings.setProperty("restirGI","true");
        View.writeEffects(view.duplicate().order(view.order()).position(Frame.EFFECTS),Config.parse(settings));
        check(IndirectReservoirs.requested(view),"Strong + spatial GI");
        for(int i=0;i<5;i++)plan.plan(view,Integer.MAX_VALUE);
        check(view.getInt(Frame.FLAGS_OFFSET)==source,"Spatial GI needs complete workgroups");
        int effects=view.getInt(Frame.EFFECTS);
        check(!IndirectReservoirs.requested(view.putInt(Frame.EFFECTS,effects|Frame.PROGRESSIVE)), "Offline GI bypass");
        view.putInt(Frame.EFFECTS,effects);
        for(int depth:new int[]{1,3,4,5})
            check(!IndirectReservoirs.requested(view.putInt(Frame.PATH_DEPTH_OFFSET,depth)), "GI depth "+depth);
        view.putInt(Frame.PATH_DEPTH_OFFSET,2);
        for(var medium:CameraMedium.values())
            check(IndirectReservoirs.requested(view.putInt(Frame.MEDIUM_OFFSET,medium.ordinal()))==(medium==CameraMedium.AIR),
                    "GI camera "+medium);
        view.putInt(Frame.MEDIUM_OFFSET,0);
        for(int quality:new int[]{0,1,2,3,4,source|View.RR_MODE_BIT})
            check(IndirectReservoirs.requested(view.putInt(Frame.FLAGS_OFFSET,quality))==(quality>=2 && quality<=4),
                    "GI filter "+quality);
        view.putInt(Frame.EFFECTS,0).putInt(Frame.FLAGS_OFFSET,source);
        check(!IndirectReservoirs.requested(view),"GI remains opt-in");
        view.putFloat(Frame.VIEW_BYTES-4,0);
        view.putInt(Frame.WATER_OFFSET,WaterPass.LOCAL|WaterPass.SUN|WaterPass.SCATTER);
        plan.reset();
        for(int i=0;i<5;i++) {
            plan.plan(view,Integer.MAX_VALUE);
            int flags=view.getInt(Frame.FLAGS_OFFSET);
            check(((flags&NativeTiles.SHORE)!=0)==(i!=2),"Shore primary routing "+i);
            if(i!=2)check((flags&(NativeTiles.AIR_PRIMARY|NativeTiles.REUSE))!=0,"Shore work list unavailable");
        }
        plan.plan(view.putInt(Frame.WATER_OFFSET,WaterPass.LOCAL|WaterPass.BOATS),Integer.MAX_VALUE);
        check((view.getInt(Frame.FLAGS_OFFSET)&NativeTiles.SHORE)==0,"Boat clipping requires full water trace");
        plan.plan(view.putInt(Frame.WATER_OFFSET,WaterPass.LOCAL).putFloat(Frame.VIEW_BYTES-4,1),Integer.MAX_VALUE);
        check((view.getInt(Frame.FLAGS_OFFSET)&NativeTiles.SHORE)!=0,"Sparse lights on water");
        plan.plan(view.putFloat(Frame.VIEW_BYTES-4,8).putInt(Frame.VIEW_BYTES-8,1),Integer.MAX_VALUE);
        check((view.getInt(Frame.FLAGS_OFFSET)&NativeTiles.SHORE)!=0,"Dense lights on water");
        view.putInt(Frame.WATER_OFFSET,0).putInt(Frame.VIEW_BYTES-8,0);
        view.putFloat(Frame.VIEW_BYTES-4,0);
        for(int[] diff:new int[][] {
                {172,CameraMedium.ICE.ordinal()}, {Frame.EFFECTS,2}, {Frame.EFFECTS,4}, {Frame.EFFECTS,8},
                {Frame.SKY_OFFSET+12,0}, {Frame.VIEW_BYTES-4,Float.floatToIntBits(8)}, {Frame.VIEW_BYTES-8,1},
                {Frame.WEATHER_OFFSET+12,Float.floatToIntBits(10)}, {PuddleMap.META,4},
                {Frame.SHADOW_OFFSET+12,0}, {Frame.VIEW_BYTES-56,Float.floatToIntBits(655)},
                {Frame.ORBIT+12,Float.floatToIntBits(.25f)}, {Frame.VIEW_BYTES-56,Float.floatToIntBits(1680)},
                {Lightning.COUNT,1}}) {
            int old=view.getInt(diff[0]);
            view.putInt(Frame.FLAGS_OFFSET,source).putInt(diff[0],diff[1]);
            plan.reset();
            plan.plan(view,Integer.MAX_VALUE);
            check((view.getInt(Frame.FLAGS_OFFSET)&(NativeTiles.AIR_PRIMARY|NativeTiles.SHORE))==0,
                    "Full optical path required for "+Arrays.toString(diff));
            view.putInt(diff[0],old);
        }
    }
    private static void testProgressiveHistory() {
        var view=ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        var history=new ProgressiveHistory();
        var tiles=new NativeTiles();
        view.putFloat(108,1).putInt(144,3840).putInt(148,2160).putInt(Frame.PATH_DEPTH_OFFSET,2);
        view.putFloat(Frame.SKY_OFFSET+12,1).putFloat(Frame.SUN_OFFSET+4,.5f);
        view.putInt(Frame.FLAGS_OFFSET,2|(1<<8)).putInt(Frame.EFFECTS,Frame.PROGRESSIVE);
        LightSet.writeCount(view,1);
        int revision=tiles.revision();
        for(int i=0;i<5;i++) {
            tiles.plan(view,Integer.MAX_VALUE);
            check(tiles.revision()==revision && (view.getInt(Frame.FLAGS_OFFSET)&NativeTiles.TRACK)==0,
                    "Progressive render cannot skip rays");
            check(history.restart(view,revision,false)==(i==0),"Unstable progressive scene revision");
        }
        view.putFloat(Frame.VIEW_BYTES,.01f);
        check(!history.restart(view,revision,false),"Small emitter drift");
        view.putFloat(Frame.VIEW_BYTES,.05f);
        check(history.restart(view,revision,false),"Cumulative emitter motion");
        view.putFloat(Frame.VIEW_BYTES+16,.5f);
        check(history.restart(view,revision,false),"Emitter color change");
        view.putFloat(Frame.SUN_OFFSET+4,.52f);
        check(!history.restart(view,revision,false),"Ordinary sun motion");
        view.putFloat(Frame.SUN_OFFSET+4,.54f);
        check(history.restart(view,revision,false),"Accumulated sun drift");
        tiles.reset();
        check(history.restart(view,tiles.revision(),false),"Mesh replacement");
        view.putInt(Lightning.COUNT,1);
        check(history.restart(view,tiles.revision(),false),"Lightning strike");
        view.putInt(Lightning.COUNT,0);
        check(history.restart(view,tiles.revision(),false),"Lightning aftermath");
        check(!history.restart(view,tiles.revision(),false),"Lighting has settled");
        check(history.restart(view,tiles.revision(),true),"Resolution or settings reset");
    }
    private static void testVolumes() {
        var defaults=Config.defaults().volumes();
        check(defaults.equals(new Config.Volumes(true,0,64,100,55,100,156,145,100,100,100)),"Shaft defaults");
        var oldSettings=new Properties();
        oldSettings.setProperty("volumeSun","270");
        check(Config.parse(oldSettings).volumes().sun()==270,"Preserve explicit sunlight intensity");
        var p=new Properties();
        for(String name:List.of("Quality","Distance","Density","Anisotropy","Sun","Moon","Local","Lightning","CloudShadows","Water"))
            p.setProperty("volume"+name,"999");
        check(Config.parse(p).volumes().equals(new Config.Volumes(true,2,192,300,90,300,300,300,300,100,300)),"Shaft maxima");
        p.replaceAll((k,v)->"-1");
        check(Config.parse(p).volumes().equals(new Config.Volumes(true,0,8,0,0,0,0,0,0,0,0)),"Shaft minima");
        p.replaceAll((k,v)->"bad");
        check(Config.parse(p).volumes().equals(defaults),"Malformed shaft numbers");
        p.setProperty("volumeDensity","100"); // Exercise the nonzero air grid independently of the preset.
        var view=ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        view.putInt(144,3840).putInt(148,2160).putFloat(44,48);
        view.putFloat(Frame.SUN_OFFSET+4,-.65f).putFloat(Frame.SUN_OFFSET+12,1);
        for(int quality=0;quality<3;quality++) {
            p.setProperty("volumeQuality",Integer.toString(quality));
            p.setProperty("volumeMoon","50");
            Volumetrics.write(view.position(Volumetrics.AIR),Config.parse(p).volumes());
            check(view.position()==Frame.HIGH_CLOUD && view.getFloat(Volumetrics.LIGHT)==.5f,"Moon or grid layout");
            view.putFloat(Frame.SKY_OFFSET+12,0);
            Volumetrics.plan(view,1<<27);
            check(view.getLong(Volumetrics.GRID)==0,"No light should skip grid");
            view.putFloat(Frame.SKY_OFFSET+12,1);
            Volumetrics.plan(view,1<<27);
            check(view.getFloat(Volumetrics.AIR+4)==48 && view.getInt(Volumetrics.GRID)==new int[]{192,320,480}[quality] &&
                    view.getInt(Volumetrics.GRID+4)==new int[]{144,192,240}[quality] &&
                    view.getInt(Volumetrics.GRID+12)==Volumetrics.SKY_PIXELS && Volumetrics.bytes(view)<(1<<27),"Bounded grid");
            long grid=view.getLong(Volumetrics.GRID);
            view.putFloat(Frame.SUN_OFFSET+4,.12f);
            Volumetrics.write(view.position(Volumetrics.AIR),Config.parse(p).volumes());
            Volumetrics.plan(view,1<<27);
            check(view.getLong(Volumetrics.GRID)==grid,"Low sun preserves the moonlight grid dimensions");
            view.putFloat(Frame.SUN_OFFSET+4,-.65f);
            Volumetrics.plan(view,1<<23);
            check(Volumetrics.bytes(view)<=(1<<23),"Grid fitting");
            check(!WaterPass.gridVolume(view),"Unindexed lights need the general water path");
            view.putInt(Frame.LIGHT_GRID,1);
            check(WaterPass.gridVolume(view)==(quality==0),"Indexed water shader follows the sample budget");
            view.putFloat(20,1).putFloat(28,.6f);
            int pairs=LightingWork.volumePairs(view,false);
            check(pairs>0 && pairs<=64 && (pairs+3)*16*view.getInt(Volumetrics.GRID)*view.getInt(Volumetrics.GRID+4)<=64<<20,
                    "Volume work exceeds its visibility masks or scratch space");
            view.putFloat(36,.8f);
            check(LightingWork.volumePairs(view,false)==0 && LightingWork.volumePairs(view,true)==pairs,
                    "Sky-only view without local lights");
            view.putFloat(36,0).putInt(Frame.FLAGS_OFFSET,NativeTiles.REUSE);
            check(LightingWork.volumePairs(view,true)==0,"Interleaved volume columns must stay inline");
            view.putInt(Frame.FLAGS_OFFSET,0);
            view.putFloat(Volumetrics.LIGHT+4,0);
            check(!WaterPass.gridVolume(view) && LightingWork.volumePairs(view,true)==0,
                    "Water without local lighting needs the general path");
            view.putInt(Frame.LIGHT_GRID,0);
        }
        p.setProperty("volumetricLighting","false");
        Volumetrics.write(view.position(Volumetrics.AIR),Config.parse(p).volumes());
        Volumetrics.plan(view,1<<27);
        check(view.getLong(Volumetrics.GRID)==0 && view.getFloat(Volumetrics.LIGHT+12)==0 &&
                Volumetrics.bytes(view)==8*Volumetrics.SKY_PIXELS,"Master switch preserves the sky table");
    }
    private static void testCloudBudget() {
        var scene=ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        scene.putFloat(44,120).putFloat(Frame.SUN_OFFSET+4,.7f).putFloat(Frame.SUN_OFFSET+12,1)
                .putFloat(Frame.SKY_OFFSET+12,1).putInt(144,960).putInt(148,540).putInt(152,1920).putInt(156,1080);
        var p=ProbeSettings.baseline();
        p.setProperty("volumetricLighting","true");
        p.setProperty("volumeQuality","2");
        p.setProperty("fogMode","1");
        p.setProperty("highClouds","true");
        p.setProperty("cloudResolution","100");
        var eye=new net.minecraft.world.phys.Vec3(0,70,0);
        for(int quality=0;quality<3;quality++) {
            p.setProperty("cloudQuality",Integer.toString(quality));
            View.writeAtmosphere(scene.position(13*16),eye,0,Config.parse(p),true);
            Volumetrics.plan(scene,1<<27);
            int side=(int)scene.getFloat(CloudHistory.SIDE);
            check(side==new int[]{368,592,800}[quality],"Cloud resolution follows output height "+quality);
            check(scene.getInt(Volumetrics.GRID+12)==Volumetrics.SKY_PIXELS+side*side,"Sky table and single hemisphere");
        }
        scene.putInt(144,3840).putInt(148,2160).putInt(152,3840).putInt(156,2160);
        p.setProperty("cloudResolution","150");
        eye=new net.minecraft.world.phys.Vec3(0,1520,0); // Above low clouds but below high clouds.
        View.writeAtmosphere(scene.position(13*16),eye,0,Config.parse(p),true);
        Volumetrics.plan(scene,1<<27);
        int side=(int)scene.getFloat(CloudHistory.SIDE);
        check(side==1344 && scene.getInt(Volumetrics.GRID+12)==Volumetrics.SKY_PIXELS+2*side*side &&
                scene.getInt(Volumetrics.GRID+4)==240 && Volumetrics.bytes(scene)<=(1<<27),"4K dual-layer sky and air");
        Volumetrics.plan(scene,1<<23);
        int fitted=(int)scene.getFloat(CloudHistory.SIDE);
        check(fitted>0 && fitted<side && fitted%16==0 &&
                scene.getInt(Volumetrics.GRID+12)==Volumetrics.SKY_PIXELS+2*fitted*fitted &&
                scene.getInt(Volumetrics.GRID)>0 && Volumetrics.bytes(scene)<=(1<<23),"Tight cloud and air budget");
        p.setProperty("cloudResolution","50");
        p.setProperty("highClouds","false");
        p.setProperty("volumetricLighting","false");
        p.setProperty("fogMode","0");
        View.writeAtmosphere(scene.position(13*16),eye,0,Config.parse(p),true);
        Volumetrics.plan(scene,1<<27);
        check(scene.getFloat(CloudHistory.SIDE)==448 && Volumetrics.bytes(scene)==8*(Volumetrics.SKY_PIXELS+448*448),
                "Low resolution above a single layer with air disabled");
        int baseBytes=Volumetrics.bytes(scene);
        int withZoom=baseBytes+8*400*224;
        check(Volumetrics.capacity(scene,withZoom)==withZoom && Volumetrics.capacity(scene,withZoom-1)==baseBytes,
                "Reserve zoom space only if the whole focus map fits");
        scene.putFloat(12,.6f).putFloat(28,.3375f);
        Volumetrics.plan(scene,1<<27);
        var history=new CloudHistory();
        check(Volumetrics.bytes(scene)==withZoom && Volumetrics.capacity(scene,1<<27)==withZoom
                && history.focusUpdate(scene,1)==400
                && history.focusUpdate(scene,0)==0,"Cache a static magnified cloud view");
        scene.putFloat(11*16,.25f);
        check(history.focusUpdate(scene,0)==0 && history.focusUpdate(scene.putFloat(32,.3f),0)==400
                && history.focusUpdate(scene.putFloat(28,.3f),0)==400 && history.focusUpdate(scene,2)==400,
                "Refresh a projected cloud view on rotation, zoom and weather but not jitter");
        Volumetrics.plan(scene,baseBytes);
        check(Volumetrics.bytes(scene)==baseBytes && Volumetrics.capacity(scene,baseBytes)==baseBytes && history.focusUpdate(scene,1)==0
                && scene.getFloat(CloudHistory.SIDE)==448,"Preserve hemispheres under storage pressure");
        scene.putFloat(12,1.7f).putFloat(28,1.f);
        Volumetrics.plan(scene,1<<27);
        check(Volumetrics.bytes(scene)==baseBytes,"Wide FOV uses the full sky alone");
        expectFailure(()->CloudHistory.fit(scene.putFloat(CloudHistory.SIDE,513),1<<27));
        p.setProperty("highClouds","true");
        p.setProperty("cartoonClouds","true");
        p.setProperty("cloudNoiseDensity","0");
        var blocks=Config.parse(p);
        var tile=blocks.clouds();
        var view=atmosphere(tile.height()+1,2,blocks,true,false);
        check(!tile.upperVisible() && view.getFloat(Frame.HIGH_CLOUD+12)==0 &&
                view.getFloat(Frame.HIGH_CLOUD+24)==3 && view.getFloat(CloudHistory.SIDE-8)>0 &&
                CloudHistory.hemispheres(view)==2 && tile.ceiling()==tile.height()+tile.layerDepth(),
                "Block deck is finite, has two sides and hides upper wisps");
        check(CloudHistory.hemispheres(atmosphere(tile.ceiling()+1,2,blocks,true,false))==1,
                "Block deck stops at its real top");
        p.setProperty("volumetricClouds","false");
        check(atmosphere(64,2,Config.parse(p),true,false).getFloat(CloudHistory.SIDE)==0,"Cloud master hides blocks");
        p.setProperty("fogMode","2");
        p.setProperty("fogSpeed","0");
        p.setProperty("fogHeight","-30");
        var sea=Config.parse(p);
        var stationary=atmosphere(100,0,sea,true,false);
        check(stationary.getLong(Frame.FOG)==atmosphere(100,200,sea,true,false).getLong(Frame.FOG)
                && stationary.getFloat(Frame.FOG+12)==2 && stationary.getFloat(Frame.FOG+16)==-30,"Stationary cloud sea");
        check(atmosphere(100,0,sea,false,true).getFloat(Frame.FOG+12)==0 &&
                atmosphere(100,0,sea,false,false).getFloat(Frame.FOG+12)==0,"Cloud sea outside overworld");
        View.writeAtmosphere(scene.position(13*16),eye,0,sea,true);
        Volumetrics.plan(scene,1<<27);
        int g=Frame.FOG_GRID;
        check(scene.getInt(g)==320 && scene.getInt(g+4)==200 && scene.getInt(g+8)==20 &&
                scene.getInt(g+12)==Volumetrics.SKY_PIXELS && Volumetrics.bytes(scene)==8*(Volumetrics.SKY_PIXELS+320*200*20),
                "Independent sea without shafts or upper clouds");
        Volumetrics.plan(scene,1<<20);
        check(scene.getInt(g)>0 && Volumetrics.bytes(scene)<=1<<20,"Fog grid exceeds storage range");
        p.setProperty("fogSpeed","100");
        var mobile=Config.parse(p);
        check(atmosphere(64,1,mobile,true,false).getLong(Frame.FOG)!=stationary.getLong(Frame.FOG),
                "Bank wind lost at world border");
        for(String key:List.of("fogMode","fogCoverage","fogDensity")) {
            p.setProperty(key,"0");
            View.writeAtmosphere(scene.position(13*16),eye,0,Config.parse(p),true);
            Volumetrics.plan(scene,1<<27);
            check(scene.getInt(g)==0 && Volumetrics.bytes(scene)==8*Volumetrics.SKY_PIXELS,"Disabled fog allocated "+key);
            p.remove(key);
        }
    }
    private static ByteBuffer atmosphere(double y,double time,Config cfg,boolean sky,boolean end) {
        var scene=ByteBuffer.allocate(Frame.VIEW_BYTES).order(ByteOrder.nativeOrder());
        var eye=new net.minecraft.world.phys.Vec3(-29_999_981.75,y,29_999_982.25);
        View.writeAtmosphere(scene.position(13*16),eye,time,cfg,sky,end);
        check(scene.position()==Frame.VIEW_BYTES-16,"Atmosphere overwrites hand or light data");
        return scene;
    }
    private static void testOrbit() {
        check(EndSky.islandWeight(0,0)==1 && EndSky.islandWeight(0,128)==1,"Main island darkening");
        float rim=EndSky.islandWeight(160,0);
        check(rim>0 && rim<1 && rim==EndSky.islandWeight(96,-128),"Main island falloff");
        check(EndSky.islandWeight(0,-224)==0 && EndSky.islandWeight(900,0)==0,"Outer island darkening");
        check(EndSky.deathWeight(0,.9f)==1 && EndSky.deathWeight(100,0)==.5f &&
                EndSky.deathWeight(100,.5f)<.5f && EndSky.deathWeight(200,.8f)==0,"Dragon death transition");
        int o=Frame.ORBIT, side=Frame.VIEW_BYTES-24;
        var cfg=Config.defaults();
        var c=cfg.clouds();
        int start=c.ceiling()+640;
        check(c.upperVisible() && start==7188,"Default cloud ceiling");
        float last=0;
        for(int i=0;i<=16;i++) {
            var rise=atmosphere(start+450*i,900,cfg,true,false);
            float blend=rise.getFloat(o+12);
            check(i==0?blend==0:blend>last && blend<=1,"Discontinuous orbit ramp");
            check(i!=8 || blend==.5f,"Orbit midpoint");
            check((rise.getFloat(side)>0)==(i<16),"Volumetric dispatch at orbit boundary");
            last=blend;
        }
        check(last==1,"Orbit blend endpoint");
        var history=new CloudHistory();
        var ground=ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        ground.put(atmosphere(80,0,cfg,true,false).rewind());
        check(history.stride(ground,false)==1 && history.stride(ground,false)==0,"Ground cloud cache");
        var high=atmosphere(100000,900,cfg,true,false);
        check(high.getFloat(o+12)==1 && high.getFloat(o+8)==.25f && high.getFloat(o+24)==100000,"Orbital scene layout");
        check(history.stride(high,false)==0 && history.stride(ground,false)==1,"Refresh clouds after orbit");
        var end=atmosphere(64,4500,cfg,false,true);
        check(end.getFloat(o+12)==-1 && end.getFloat(o+8)==.25f && end.getFloat(side)==0,"End at island height");
        for(int i=0;i<2;i++) {
            double expected=((i==0?-29_999_981.75:29_999_982.25)-(i==0?11:5)*4500.)*c.noiseDensity()/1470000.;
            check(Math.abs(end.getFloat(o+i*4)-(expected-64*Math.floor(expected/64)))<.000004,"Cloud origin precision");
        }
        var nether=atmosphere(100000,0,cfg,false,false);
        check(nether.getFloat(o+12)==0 && nether.getFloat(side)==0,"Orbital sky leaked into fog-only world");
        var p=new Properties();
        p.setProperty("volumetricClouds","false");
        var off=atmosphere(64,0,Config.parse(p),false,true);
        check(off.getFloat(o+12)==-1 && off.getFloat(o+44)==0,"Cloud switch must preserve End ring");
        p.setProperty("cloudHeight","3000");
        p.setProperty("cloudThickness","2000");
        check(atmosphere(5000,0,Config.parse(p),true,false).getFloat(o+12)==0,"Orbit started inside high cloud layer");
    }
    private static void testCloudHistory() {
        testCloudBudget();
        var noise=ByteBuffer.allocate(CloudNoise.BYTES);
        CloudNoise.fill(noise);
        var source=new java.util.SplittableRandom(0x56b10c);
        int[] variation=new int[4];
        for(int i=0;i<noise.capacity();i+=16) {
            int r=source.nextInt();
            for(int j=0;j<4;j++) {
                int p=i+j*4;
                check(noise.get(p)==(byte)(r>>>(8*j)),"Cloud texture changed the shared value noise");
                int next=(p&~255)|((p+4)&255);
                for(int channel=1;channel<=3;channel++)
                    variation[channel]+=Math.abs((noise.get(p+channel)&255)-(noise.get(next+channel)&255));
            }
        }
        check(variation[1]>0 && variation[1]<variation[2] && variation[2]<variation[3],"Missing billow scales");
        var history=new CloudHistory();
        var scene=ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        int origin=Frame.VIEW_BYTES-64;
        scene.putFloat(origin+8,68).putFloat(origin+16,700).putFloat(origin+20,440)
                .putFloat(origin+36,4).putFloat(origin+40,512).putFloat(origin+44,16);
        check(history.stride(scene,false)==1,"Uninitialized sky map");
        check(history.stride(scene,false)==0,"Static sky map dispatched");
        for(int i=1;i<=8;i++) {
            scene.putInt(160,i).putFloat(origin,.00038f*i);
            check(history.stride(scene,false)==2,"Slow wind invalidated the whole sky map");
        }
        for (int i = 9; i <= 11; i++) {
            scene.putInt(160, i);
            check(history.stride(scene, false) == 2, "Stopped wind left a stale quadrant");
        }
        check(history.stride(scene.putInt(160,12),false)==0,"Incomplete static convergence");
        check(history.stride(scene.putFloat(origin,.04f),false)==1,"Rapid motion");
        check(history.stride(scene.putFloat(origin+8,800),false)==1,"Entered cloud layer");
        check(history.stride(scene.putFloat(124,.7f),false)==1,"Weather change");
        check(history.stride(scene.putFloat(Frame.WEATHER_OFFSET+4,.25f),false)==1,"Thunder change");
        scene.putInt(Lightning.COUNT,1).putFloat(Weather.END+12,1);
        check(history.stride(scene,false)==1 && history.stride(scene.putFloat(Weather.END+12,.3f),false)==1,
                "Lighting a partial cloud map");
        check(history.stride(scene.putFloat(Weather.END+12,-1),false)==1 && history.stride(scene,false)==0,
                "Cloud flash did not retire in quiet mode");
        scene.putInt(Lightning.COUNT,0);
        check(history.stride(scene.putFloat(116,-.2f),false)==1,"Sun change");
        check(history.stride(scene.putFloat(origin+40,704),false)==1,"Quality change");
        check(history.stride(scene.putFloat(origin+40,0),false)==0,"Disabled clouds");
        check(history.stride(scene.putFloat(origin+40,704),false)==1,"Re-enabled clouds");
        check(history.stride(scene,true)==1,"Camera reset");
        scene.putFloat(Frame.HIGH_CLOUD+12,.45f);
        check(history.stride(scene,false)==1,"Enabled high clouds");
        scene.putFloat(Frame.HIGH_CLOUD,.00015f);
        check(history.stride(scene,false)==2,"Gradual high drift");
        scene.putFloat(Frame.HIGH_CLOUD+24,2);
        check(history.stride(scene,false)==1,"Low cloud type change");
        scene.putFloat(Frame.HIGH_CLOUD+28,1);
        check(history.stride(scene,false)==1,"Upper cloud type change");
        scene.putFloat(Frame.HIGH_CLOUD+16,2960);
        check(history.stride(scene,false)==1,"Upper cloud height change");
        scene.putFloat(origin,255.9996f).putFloat(origin+8,700).putFloat(CloudHistory.SIDE,1344)
                .putFloat(Frame.HIGH_CLOUD,63.9998f).putFloat(Frame.HIGH_CLOUD+20,240);
        check(history.stride(scene,false)==1,"Finer cloud map");
        check(history.stride(scene.putFloat(origin,.0001f).putFloat(Frame.HIGH_CLOUD,.0001f),false)==2,
                "Wind wrap invalidated all directions");
        check(history.stride(scene.putFloat(origin+8,700.01f),false)==1,"Crossed cloud base without a full refresh");
        check(history.stride(scene.putFloat(origin+8,700.05f),false)==2,"Small vertical camera movement");
        check(history.stride(scene.putFloat(origin,.00175f),false)==1,"High-resolution cloud drift");
    }
    private static void testWeather() {
        var data=ByteBuffer.allocate(Frame.HEADER+16).order(ByteOrder.nativeOrder());
        var source=new net.minecraft.client.renderer.state.level.WeatherRenderState();
        var eye=new net.minecraft.world.phys.Vec3(-29999990.125,96.375,29999998.875);
        int x=(int)Math.floor(eye.x),z=(int)Math.floor(eye.z);
        source.radius=10;
        source.intensity=.62f;
        source.rainColumns.add(new net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance(
                x,z,93,106,0,0,0xf00030));
        source.snowColumns.add(new net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance(
                x+10,z+10,100,106,0,0,0xf00000));
        source.rainColumns.add(new net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance(
                x-10,z-10,106,106,0,0,0));
        source.snowColumns.add(new net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance(
                x+11,z,95,100,0,0,0));
        int base=Frame.WEATHER_OFFSET;
        data.putLong(base-8,-1).putLong(Frame.HEADER,-1).position(Frame.VIEW_BYTES);
        Weather.writeColumns(data,source,eye,1000000L*20480+3,.25f,.8f,true);
        check(data.getFloat(base)==.62f && data.getFloat(base+4)==.62f && data.getFloat(base+12)==10,"Weather levels");
        check(data.getFloat(base+8)==3.25f/20 && data.getFloat(base+24)==.875f &&
                data.getFloat(base+28)==.875f && data.getInt(base+16)==x && data.getInt(base+20)==z,"World border phase");
        for(int i=0;i<441;i++)check(data.getInt(Weather.COLUMNS+i*4)==
                (i==220?0x0afdf301:i==440?0x0a04f002:0),"Column "+i);
        check(data.position()==Frame.VIEW_BYTES && data.getLong(base-8)==-1 &&
                data.getLong(Frame.HEADER)==-1,"Weather overwrote emitters or instance table");
        source.rainColumns.clear();
        source.radius=3;
        Weather.writeColumns(data,source,eye,-1,0,0,true);
        check(data.getInt(Weather.COLUMNS+220*4)==0 && data.getInt(Weather.COLUMNS+440*4)==0,"Stale precipitation");
        Weather.writeColumns(data,source,eye,1,0,1,false);
        check(data.getFloat(base)==0 && data.getFloat(base+4)==0 && data.getFloat(base+12)==0,"Skyless weather");
        source.reset();
        Weather.writeColumns(data,source,eye,1,0,0,true);
        check(data.getFloat(base+12)==0,"Empty weather still dispatches");
        var drops=new RainImpacts();
        int[] hits=new int[441];
        drops.drop(x+.25,95.875,z+.75);
        drops.drop(x+11,96,z+.25);
        drops.drop(x+1,79,z);
        drops.capture(hits,eye);
        check(hits[220]==0x1ff0c040 && Arrays.stream(hits).filter(v->v!=0).count()==1,
                "World border impact or clipped splash");
        drops.advance();
        drops.capture(hits,eye.add(1,0,0));
        check(hits[219]==0x2ff0c040 && hits[220]==0,"Impact moved with camera");
        for(int i=0;i<777;i++)drops.drop(x+.125,96,z+.25);
        drops.capture(hits,eye);
        Weather.writeImpacts(data,hits,.75f);
        check(data.getInt(Frame.SPLASHES+220*4)==0x10004020 &&
                data.getFloat(Frame.SPLASHES+441*4)==.75f && data.getLong(Frame.HEADER)==-1,"Splash packing");
        for(int i=0;i<4;i++)drops.advance();
        drops.capture(hits,eye);
        check(Arrays.stream(hits).allMatch(v->v==0),"Expired rain impacts");
        source.intensity=1;
        Weather.writeColumns(data,source,new net.minecraft.world.phys.Vec3(-.25,50,17.5),1,0,0,true);
        check(data.getFloat(base+12)==0 && data.getInt(base+16)==-1 && data.getInt(base+20)==17 &&
                data.getFloat(base+24)==.75f,"Dry camera lost world coordinates for visible puddles");
        var packed=ByteBuffer.allocate(Frame.SCENE_BYTES).order(ByteOrder.nativeOrder());
        int start=Frame.SCENE_BYTES-PuddleMap.MAX_BYTES;
        packed.position(start).putLong(start-8,123456789L);
        var map=new PuddleMap.Snapshot();
        map.radius=PuddleMap.MAX_RADIUS;
        map.tiles[0]=new short[256];
        map.tiles[0][0]=-43;
        map.tiles[PuddleMap.AREA-1]=new short[256];
        map.tiles[PuddleMap.AREA-1][255]=173;
        map.append(packed);
        check(packed.position()==Frame.SCENE_BYTES && packed.getLong(start-8)==123456789L &&
                packed.getInt(PuddleMap.META)==32 && packed.getInt(PuddleMap.META+4)*16+Frame.HEADER==start,
                "Puddles overlap instances or strike data");
        check(packed.getShort(start)==-43 && packed.getShort(start+512)==PuddleMap.DRY &&
                packed.getShort(Frame.SCENE_BYTES-2)==173,"Height field limits and missing chunks");
    }
    private static void testVersions() throws Exception {
        try (var stream = Checks.class.getResourceAsStream("/fabric.mod.json")) {
            var metadata = com.google.gson.JsonParser.parseReader(new java.io.InputStreamReader(stream,
                    java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            var modVersion = metadata.get("version").getAsString();
            String baseVersion = modVersion.endsWith("-dev") ? modVersion.substring(0, modVersion.length() - 4) : modVersion;
            check(!modVersion.contains("${") && ModArtifact.SOURCE_VERSION.matcher(baseVersion).matches(),
                    "Invalid expanded mod version: " + modVersion);
            var declared = metadata.getAsJsonObject("depends").get("minecraft").getAsString();
            check("26.4.x".equals(declared), "Exact requested Minecraft dependency");
            var predicate = net.fabricmc.loader.api.metadata.version.VersionPredicate.parse(declared);
            for (var version : List.of("26.3", "26.4", "26.4.0", "26.4.1", "26.4.2", "26.4.99", "26.5", "27.4")) {
                boolean matches = predicate.test(net.fabricmc.loader.api.Version.parse(version));
                check(matches == List.of("26.4", "26.4.0", "26.4.1", "26.4.2", "26.4.99").contains(version), "Fabric predicate " + version);
            }
        }
    }
    private static void testUploadMemory() {
        int cached=VK12.VK_MEMORY_PROPERTY_HOST_CACHED_BIT;
        int visible=VK12.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
        int required=visible|VK12.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
        int[] types={VK12.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,required,visible|cached,required|cached};
        check(Gpu.selectMemoryType(types,15,required,cached)==3,"Prefer coherent CPU-cached frame uploads");
        check(Gpu.selectMemoryType(types,7,required,cached)==1,"Ignore unsupported and noncoherent mappings");
        check(Gpu.selectMemoryType(types,15,required,0)==1,"Keep the first matching streaming allocation");
        check(Gpu.selectMemoryType(types,15,VK12.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,0)==0,"Device-local storage");
    }
    private static void testDescriptorLimits() {
        try (var s = MemoryStack.stackPush()) {
            var limits = VkPhysicalDeviceProperties2.calloc(s).sType$Default().properties().limits();
            var accel = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(s).sType$Default();
            var core = org.lwjgl.system.MemoryUtil.memByteBuffer(limits.address(), limits.sizeof());
            var ray = org.lwjgl.system.MemoryUtil.memByteBuffer(accel.address(), accel.sizeof());
            int[] coreOffsets = {
                VkPhysicalDeviceLimits.MAXPERSTAGEDESCRIPTORSAMPLEDIMAGES,
                VkPhysicalDeviceLimits.MAXDESCRIPTORSETSAMPLEDIMAGES,
                VkPhysicalDeviceLimits.MAXPERSTAGEDESCRIPTORSTORAGEBUFFERS,
                VkPhysicalDeviceLimits.MAXDESCRIPTORSETSTORAGEBUFFERS,
                VkPhysicalDeviceLimits.MAXPERSTAGEDESCRIPTORSAMPLERS,
                VkPhysicalDeviceLimits.MAXDESCRIPTORSETSAMPLERS,
                VkPhysicalDeviceLimits.MAXPERSTAGERESOURCES,
                VkPhysicalDeviceLimits.MAXSTORAGEBUFFERRANGE,
                VkPhysicalDeviceLimits.MAXPERSTAGEDESCRIPTORSTORAGEIMAGES,
                VkPhysicalDeviceLimits.MAXDESCRIPTORSETSTORAGEIMAGES
            };
            int[] asOffsets = {
                VkPhysicalDeviceAccelerationStructurePropertiesKHR.MAXPERSTAGEDESCRIPTORACCELERATIONSTRUCTURES,
                VkPhysicalDeviceAccelerationStructurePropertiesKHR.MAXDESCRIPTORSETACCELERATIONSTRUCTURES
            };
            int[] min = {65, 65, 8, 8, 2, 2, 77, Frame.SCENE_BYTES, 1, 1, 1, 1};
            String[] names = {"maxPerStageDescriptorSampledImages", "maxDescriptorSetSampledImages",
                "maxPerStageDescriptorStorageBuffers", "maxDescriptorSetStorageBuffers", "maxPerStageDescriptorSamplers",
                "maxDescriptorSetSamplers", "maxPerStageResources", "maxStorageBufferRange",
                "maxPerStageDescriptorStorageImages", "maxDescriptorSetStorageImages",
                "maxPerStageDescriptorAccelerationStructures", "maxDescriptorSetAccelerationStructures"};
            // Values reported by the RTX 5090 D, driver 621.47, in the failing case.
            for (int offset : coreOffsets) core.putInt(offset, 1 << 20);
            for (int offset : asOffsets) ray.putInt(offset, 1 << 20);
            core.putInt(coreOffsets[6], 0xffffffff).putInt(coreOffsets[7], 0xffffffff);
            check(limits.maxPerStageResources() < Dynamic.TEXTURES + 8, "0.1.0 regression fixture");
            RayLayout.validate(limits, accel);
            check(RayLayout.hostRange(limits.maxStorageBufferRange()) == Integer.MAX_VALUE, "unsigned range clamp");
            check(RayLayout.hostRange(1 << 27) == 1 << 27, "ordinary range");
            for (int i = 0; i < names.length; i++) {
                ByteBuffer data = i < coreOffsets.length ? core : ray;
                int offset = i < coreOffsets.length ? coreOffsets[i] : asOffsets[i - coreOffsets.length];
                for (int good : new int[]{min[i], Integer.MAX_VALUE, Integer.MIN_VALUE, -1}) {
                    data.putInt(offset, good);
                    RayLayout.validate(limits, accel);
                }
                data.putInt(offset, min[i] - 1);
                try {
                    RayLayout.validate(limits, accel);
                    throw new AssertionError("Unreported limit " + names[i]);
                } catch (UnsupportedOperationException e) {
                    check(e.getMessage().contains(names[i] + " = " + (min[i] - 1) + "，"), "Limit diagnostic " + names[i]);
                }
                data.putInt(offset, min[i]);
            }
            RayLayout.validate(limits, accel);
            System.out.println("  RT descriptor limits: 5090 D fixture and unsigned boundaries passed; low limits rejected");
        }
    }
    private static void testPacking() {
        ByteBuffer b = ByteBuffer.allocate(160).order(ByteOrder.nativeOrder());
        b.position(8);
        for (int i = 0; i < 2; i++) {
            b.putInt(8 + i * 24, 0x004a1826 + i).putInt(13 + i * 24, 0xcc345678).putInt(28 + i * 24, i);
        }
        var faces = Geometry.readFaces(b, 2, 24, 2);
        check(Arrays.equals(faces, new int[]{0x004a1826, 0x345678, 0, 0x004a1827, 0x345678, 1}), "Packed face tint or offset");
        check(b.position() == 8, "Changed vanilla buffer position");
        b.putLong(20,0x00f000f000f000f0L);
        check(Geometry.readSkylight(b,2,24)==null,"Block light mislabeled as daylight");
        b.putLong(44,0xf000818052011004L);
        int[] sky=Geometry.readSkylight(b,2,24);
        check(Arrays.equals(sky,new int[]{0,0xf0815210}) && b.position()==8,"Lost sky corner samples");
        var corners=ByteBuffer.allocate(8+2*32).order(ByteOrder.nativeOrder()).position(8);
        corners.putInt(16,0xffaa5500).putInt(48,-1);
        short[] shades=Geometry.readShade(corners,2,32,new int[]{0,0xf0402000});
        check(Arrays.equals(shades,new short[]{(short)0xfa50,0x008f}) && corners.position()==8,
                "Corner occlusion or skylight fade lost in a strided buffer");
        check(Geometry.readShade(corners,2,32,new int[]{0x40404040,0xf0f0f0f0})==null,
                "Daylit sections should not allocate cave shading");
        for(int i=0;i<4;i++) {
            int light=sky[1]>>>(8*i)&255;
            check(Geometry.cornerMaterial(Geometry.CUTOUT,sky[1],i)==(Geometry.CUTOUT|light<<12),"Sky encoding");
            int water=Geometry.GLASS|Geometry.WATER;
            check(Geometry.cornerMaterial(Geometry.GLOW,sky[1],shades[0],i)==
                    (Geometry.GLOW|light<<12|(5*i)<<20),"Shadow fill overwrote the ore tag or skylight");
            int active=Geometry.GLOW|(9<<8)|(0x624<<12);
            check(Geometry.cornerTint(0xff643219,active,0xf0a05000,0x369c,i)==
                    (0x643219|(5*i<<28)|((12-3*i)<<24)),"Active ore lost sky, shade or tint");
            check(Geometry.cornerTint(0x80643219,active|Geometry.CUTOUT,0,0,i)==0x80643219,
                    "Cutout ore coverage changed");
            check(Geometry.cornerMaterial(water,sky[1],shades[0],i)==(water|light<<12),"Fill turned water into a pane join");
            check(Geometry.cornerMaterial(water,sky[1],i)==(water|light<<12),"Water sky encoding");
            for(int flags:new int[]{Geometry.GLASS,Geometry.ICE,Geometry.LAVA,Geometry.DYNAMIC,Geometry.WATER,
                    water|Geometry.SEALED,Geometry.GLASS|Geometry.FULL_GLASS|56<<12,
                    14<<Geometry.EMISSION | 0x916<<12})
                check(Geometry.cornerMaterial(flags,sky[1],shades[0],i)==flags,"Fill overwrote material data");
        }
        var packed=new PackedQuads(faces,new int[2*4*6],new int[]{Geometry.CUTOUT,Geometry.CUTOUT},
                new int[]{0x10203040,sky[1]},shades);
        var excluded=new BitSet(); excluded.set(0);
        var subset=packed.without(excluded);
        check(Arrays.equals(subset.faces(),Arrays.copyOfRange(faces,3,6))
                && Arrays.equals(subset.skylight(),new int[]{sky[1]})
                && Arrays.equals(subset.shade(),new short[]{shades[1]}),"Mesh split lost corner lighting");
        expectFailure(() -> Geometry.readFaces(b, 2, 24, 1));
        expectFailure(() -> Geometry.readFaces(b, 9, 24, 2));
        expectFailure(() -> Geometry.readFaces(b, 2, 16, 2));
        b.clear();
        Geometry.indices(b, 2);
        b.flip();
        for (int k : new int[]{0, 1, 2, 2, 3, 0, 4, 5, 6, 6, 7, 4}) check(b.getInt() == k, "Triangle winding");
        check((Geometry.material(0, "block/water_still", 0) & 6) == 6, "water");
        check((Geometry.material(0, "block/redstone_lamp", 0) >> 8) == 0, "unlit");
        check((Geometry.material(0, "block/torch", 0) >> 8) >= 13, "torch");
        check((Geometry.material(0, "block/gold_block", 0) & Geometry.METAL) != 0, "metal");
        try (var s = MemoryStack.stackPush()) {
            ByteBuffer data = s.malloc(64).order(ByteOrder.nativeOrder());
            for (int i = 0; i < 64; i += 8) data.putLong(i, -1L);
            Accel.writeInstance(data, 0x123456, 2, 0x1234567890L, -4.25f, 64.125f, 1.5f);
            check(data.position() == VkAccelerationStructureInstanceKHR.SIZEOF, "TLAS instance bytes");
            var instance = new VkAccelerationStructureInstanceKHR(data.flip());
            check(instance.instanceCustomIndex() == 0x123456 && instance.mask() == 2, "mask or custom index");
            check(instance.accelerationStructureReference() == 0x1234567890L, "BLAS address");
            check(instance.flags() == 1 && instance.instanceShaderBindingTableRecordOffset() == 0, "AS flags");
            for (int row = 0; row < 3; row++) for (int col = 0; col < 3; col++)
                check(instance.transform().matrix(4*row+col) == (row == col ? 1 : 0), "TLAS basis");
            check(instance.transform().matrix(3) == -4.25f && instance.transform().matrix(7) == 64.125f
                    && instance.transform().matrix(11) == 1.5f, "TLAS transform");
        }
        for (int k = 0; k < 128; k++) {
            var v = View.halton(k + 1, 2);
            check(v >= 0 && v < 1 && View.halton(k + 1, 3) < 1, "Jitter range");
        }
        check(Accel.align(257, 256) == 512 && Accel.align(512, 512) == 512, "scratch alignment");
    }
    private static void testAtlas() {
        var src = ByteBuffer.allocate(4 * 8).order(ByteOrder.nativeOrder());
        var dst = ByteBuffer.allocate(4 * 36).order(ByteOrder.nativeOrder());
        int[] colors = {0xff123456, 0xff112233, 0xff654321, 0xff0000ff, 0xffffffff, 0x00123456, 0x00ffeedd, 0xff998877};
        for (int c : colors) src.putInt(c);
        src.flip();
        for (int alpha : new int[]{0, 1, 78, 127, 128, 239, 255, 256}) {
            AtlasTransfers.blit(src, 4, 0, 2, alpha, 2, 2, dst, 7, 6, 4, 4);
            for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) {
                int a = (y / 2) * 4 + x / 2, b = a + 2;
                int pixel = dst.getInt((7 + x + y * 6) * 4);
                for (int k = 0; k < 32; k += 8) {
                    int ref = (((colors[a] >>> k) & 255) * (256 - alpha) + ((colors[b] >>> k) & 255) * alpha) / 256;
                    check(((pixel >>> k) & 255) == ref, "Tint, alpha, stride or sprite padding");
                }
            }
        }
        AtlasTransfers.blit(src, 4, 2, 0, 0, 2, 2, dst, 0, 3, 2, 2);
        check(dst.getInt(0) == colors[2] && dst.getInt(16) == colors[7], "Unpadded frame");
        check(src.position() == 0 && dst.position() == 0, "Moved caller's buffer position");
    }
    private static void testAllocator() {
        var pool = new FreeList(1 << 20);
        var random = new java.util.Random(264);
        var active = new ArrayList<int[]>();
        var used = new BitSet(4096);
        for (int i = 0; i < 12000; i++) {
            if (active.isEmpty() || random.nextBoolean()) {
                int size = random.nextInt(60000) + 1;
                int start = pool.take(size);
                if (start < 0) continue;
                int lo = start / 256, hi = lo + FreeList.padded(size) / 256;
                check(start % 256 == 0 && hi <= 4096 && used.get(lo, hi).isEmpty(), "Arena overlap");
                used.set(lo, hi);
                active.add(new int[]{start, size, hi});
            } else {
                var a = active.remove(random.nextInt(active.size()));
                used.clear(a[0] / 256, a[2]);
                pool.give(a[0], a[1]);
            }
        }
        for (var a : active) pool.give(a[0], a[1]);
        check(pool.empty(), "Leaked arena region");
        expectFailure(() -> pool.give(0, 512));
        expectFailure(() -> FreeList.padded(Long.MAX_VALUE));
    }
    private static void testIndigoStream() {
        // 26.4.x: three 32-byte instances referencing two 128-byte quad records.
        int offset = 16, size = 3 * 32 + 2 * 128;
        var input = ByteBuffer.allocateDirect(offset + size).order(ByteOrder.nativeOrder());
        input.position(offset);
        int[] refs = {0, 1, 0};
        for (int i = 0; i < 3; i++) {
            int h = offset + i * 32;
            input.putInt(h, (7 + i * 15) | (22 << 8) | (37 << 16));
            input.putInt(h + 4, Integer.rotateLeft(i == 1 ? 0x803366ff : 0xffffffff, 8));
            input.putInt(h + 20, refs[i]);
        }
        for (int m = 0; m < 2; m++) for (int i = 0; i < 4; i++) {
            int ptr = offset + 3 * 32 + m * 128 + i * 32;
            float x = (i == 1 || i == 2) ? 1 : 0, y = i >= 2 ? 1 : 0;
            input.putFloat(ptr, x).putFloat(ptr + 4, y).putFloat(ptr + 8, .375f);
            input.putFloat(ptr + 12, m * .5f + x * .125f).putFloat(ptr + 16, y * .125f);
            input.putInt(ptr + 20, m == 1 ? 0xff80ffff : 0xffffffff);
        }
        var atlas = new BlockSpriteIndex();
        atlas.add(0, 0, .125f, .125f, "block/water_still");
        atlas.add(.5f, 0, .625f, .125f, "block/torch");
        var layer = Geometry.decode(input.asReadOnlyBuffer(), 3, 32, 128, 0, List.of(), atlas);
        check(layer instanceof PackedQuads && layer.count() == 3, "Packed-only faces including baked face zero");
        var states = new BlockLights.Emitter[4096];
        states[0x211] = new BlockLights.Emitter("torch", 14, false);
        states[0x210] = new BlockLights.Emitter("sea_pickle", 6, false);
        BlockLights.bind(states, layer);
        check(states[0x211].finish(0x211).intensity() > 0, "Packed emitter recovery");
        check(!states[0x210].any, "Waterlogged light should not bind to the water surface");
        check(input.position() == offset, "Source position");
        int at = offset + 20;
        input.putInt(at, 2);
        expectFailure(() -> Geometry.decode(input, 3, 32, 128, 0, List.of(), atlas));
        input.putInt(at, 0); input.limit(input.limit() - 1);
        expectFailure(() -> Geometry.decode(input, 3, 32, 128, 0, List.of(), atlas));
        input.clear();
        while (input.hasRemaining()) input.put((byte) 0);
        var out = ByteBuffer.allocate(Geometry.QUAD * 3).order(ByteOrder.nativeOrder());
        layer.write(out);
        check(out.position() == 3 * Geometry.QUAD, "Output size");
        check(out.getFloat(0) == 0 && out.getFloat(4) == 1 && out.getFloat(8) == 2.375f, "Block offset and corner XYZ");
        check((out.getInt(24) & Geometry.WATER) != 0 && out.getFloat(Geometry.QUAD + 12) == .5f, "Water and texture UVs");
        check((out.getInt(24) >>> 8 & 15) == 0, "Water surface emitted light");
        check((out.getInt(Geometry.QUAD + 24) >>> 8 & 0xffff) == 0x211e, "Packed owner and emission");
        check(out.getInt(Geometry.QUAD + 20) == 0x801a66ff, "Instance tint times corner tint");
        check(out.getFloat(2 * Geometry.QUAD) == 2 && out.getInt(2 * Geometry.QUAD + 20) == -1, "Duplicate model survives recycling");
        System.out.println("  Packed Indigo mesh: empty vanilla list, repeated indices, UVs, alpha, lights and recycled source passed");
    }
    private static void testModelChoices() {
        var options = new Properties();
        var oldProfile = Config.parse(options);
        check(oldProfile.dlssPreset() == DlssPreset.AUTO && oldProfile.rrPreset() == DlssPreset.AUTO
                && oldProfile.fsrVersion() == FsrVersion.AUTO, "Old profiles use automatic models");
        options.setProperty("dlssPreset", "D");
        options.setProperty("rrPreset", "M");
        options.setProperty("fsrVersion", "unknown");
        var sanitized = Config.parse(options);
        check(sanitized.dlssPreset() == DlssPreset.AUTO && sanitized.rrPreset() == DlssPreset.AUTO
                && sanitized.fsrVersion() == FsrVersion.AUTO, "Reject incompatible model choices");
        var providers = FsrVersion.providers("3.1.0", "2.3.4", "3.1.6*", "3.1.6", "9.0.0", "unknown");
        check(providers.size() == 2 && "2.3.4".equals(providers.get(FsrVersion.FSR_2_3))
                && "3.1.6*".equals(providers.get(FsrVersion.FSR_3_1)), "Use the newest supported FSR provider");
    }

    private static void testFixedSizes() throws Exception {
        var p = new Properties();
        p.setProperty("bounces", "99");
        var bad = Config.parse(p);
        check(bad.reconstruction() == Reconstruction.NATIVE && bad.bounces() == 5, "Config clamping");
        check(bad.specularBounces() == 3, "Legacy diffuse depth must not set the reflection limit");
        p.setProperty("specularBounces", "0");
        check(Config.parse(p).specularBounces() == 1, "Single reflection lower bound");
        var cfg = Config.parse(new Properties());
        check(cfg.celestialTilt() == 9 && cfg.shadowWidth() == 4 && cfg.sunShadowSmoothing() == 100
                && cfg.handLighting() && cfg.firstPersonPlayer() && !cfg.stainedGlassTexture(), "Lighting defaults");
        check(!cfg.leafCulling(),"Leaf culling must be opt-in for existing worlds");
        var aoView=ByteBuffer.allocate(Frame.EFFECT_BYTES);
        View.writeEffects(aoView,cfg);
        int base=aoView.getInt(0), ambient=Frame.AO-Frame.EFFECTS;
        check(Frame.AO==Frame.LENS+16 && ambient+16==Frame.EFFECT_BYTES && aoView.position()==Frame.EFFECT_BYTES,
                "RTAO must keep the lens, reflection depth and volume offsets distinct");
        check(cfg.effects().rtao() && cfg.effects().aoStrength()==70 && cfg.effects().aoRadius()==100 &&
                aoView.getFloat(ambient)==.7f && aoView.getFloat(ambient+4)==1f && aoView.getLong(ambient+8)==0,
                "RTAO defaults and GPU layout");
        check(cfg.effects().subsurfaceScattering()==100,"Subsurface default");
        for(int value:new int[]{-3,0,37,100,162,200,210}) {
            var properties=cfg.properties();
            properties.setProperty("subsurfaceScattering",Integer.toString(value));
            properties.setProperty("stageDebug","true");
            View.writeEffects(aoView.clear(),Config.parse(properties));
            int word=aoView.getInt(0);
            check(((byte)(word>>>Frame.SCATTER_SHIFT))+100==Math.clamp(value,0,200)
                    && (word&~(255<<Frame.SCATTER_SHIFT))==(base|Frame.STAGE_DEBUG),"Subsurface gain overlaps render flags");
        }
        var ao=cfg.properties();
        ao.setProperty("aoStrength","108");
        ao.setProperty("aoRadius","300");
        View.writeEffects(aoView.clear(),Config.parse(ao));
        check(aoView.getInt(0)==base && aoView.getFloat(ambient)==1f && aoView.getFloat(ambient+4)==2.5f,
                "RTAO range overlaps material flags");
        ao.setProperty("stageDebug","true");
        View.writeEffects(aoView.clear(),Config.parse(ao));
        check(aoView.getInt(0)==(base|Frame.STAGE_DEBUG) && aoView.getFloat(ambient)==1f &&
                aoView.getFloat(ambient+4)==2.5f, "Debug flag overlaps RTAO");
        ao.setProperty("restirGI","true");
        View.writeEffects(aoView.clear(),Config.parse(ao));
        check(aoView.getInt(0)==(base|Frame.STAGE_DEBUG|Frame.RESTIR_GI) &&
                (aoView.getInt(0)&(DistantTerrain.ENABLED|DistantTerrain.FORWARD_Z|DistantTerrain.OPAQUE|DistantTerrain.RAY_MESH))==0,
                "GI and stage debug must not activate distant terrain");
        for(String key:List.of("rtao","aoStrength","fillLightStrength","bounces")) {
            var disabled=cfg.properties();
            disabled.setProperty(key,key.equals("rtao")?"false":key.equals("bounces")?"1":"0");
            View.writeEffects(aoView.clear(),Config.parse(disabled));
            check(aoView.getInt(0)==base && aoView.getLong(ambient)==0,"Unexpected RTAO with "+key+" disabled");
        }
        var legacy = new Properties();
        for (int i = 0; i <= 3; i++) for (boolean enabled : List.of(false, true)) {
            legacy.setProperty("shadowBlur", Integer.toString(i));
            legacy.setProperty("pcfShadows", Boolean.toString(enabled));
            var migrated = Config.parse(legacy);
            check(migrated.shadowWidth() == new int[]{0, 33, 67, 100}[i] &&
                    migrated.sunShadowSmoothing() == (enabled && i > 0 ? 100 : 0), "Legacy shadows " + i + " " + enabled);
            check(!migrated.properties().containsKey("shadowBlur") && !migrated.properties().containsKey("pcfShadows"),
                    "Obsolete shadow settings");
        }
        legacy.setProperty("shadowWidth", "-4");
        legacy.setProperty("sunShadowSmoothing", "150");
        check(Config.parse(legacy).shadowWidth() == 0 && Config.parse(legacy).sunShadowSmoothing() == 100, "Slider limits");
        var shadows = ByteBuffer.allocate(16).order(ByteOrder.nativeOrder());
        float[] previous = {-1, -1, -1, -1};
        for (int i = 0; i <= 100; i++) {
            View.writeShadows(shadows.clear(), i, i);
            float angle = shadows.getFloat(0);
            check((angle <= View.LOW_SUN_RADIUS) == (i <= 33) && (angle <= .039f) == (i <= 67),
                    "Shadow sampling budget " + i);
            check(shadows.getFloat(4) < 1 && shadows.getFloat(8) <= .15f, "Bounded emitter disk");
            if (i == 4) check(angle == .00465f && shadows.getFloat(8) < .03f, "Default daylight footprint");
            if (i == 100) check(angle >= .06f, "Wide daylight penumbra");
            for (int j = 0; j < 4; j++) {
                float value = shadows.getFloat(4 * j);
                check(value > previous[j] && value <= 1 && (i > 0 || value == 0), "Shadow slider " + i + " channel " + j);
                previous[j] = value;
            }
        }
        check(cfg.grading().equals(new Config.Grading(Config.ToneMap.REINHARD,Config.AutoExposure.CENTER_WEIGHTED,0,103,94,0,0,0,0,0,0,100,100,100)),"Current grading defaults");
        check(View.flags(cfg)>>>Frame.EXPOSURE_SHIFT==Config.AutoExposure.CENTER_WEIGHTED.ordinal(),"Default exposure flag");
        check(cfg.lens().equals(new Config.Lens(false,true,6,100,false,70)), "Default lens");
        var lensSettings=cfg.properties();
        lensSettings.setProperty("depthOfField","true");
        lensSettings.setProperty("autoFocus","false");
        lensSettings.setProperty("focusDistance","999");
        lensSettings.setProperty("dofStrength","250");
        lensSettings.setProperty("catEye","true");
        lensSettings.setProperty("catEyeStrength","150");
        lensSettings.setProperty("specularBounces","99");
        var lensConfig=Config.parse(lensSettings);
        check(lensConfig.lens().equals(new Config.Lens(true,false,128,200,true,100)),"Lens input ranges");
        var lensView=ByteBuffer.allocate(Frame.EFFECT_BYTES);
        View.writeEffects(lensView,lensConfig);
        int lens=Frame.LENS-Frame.EFFECTS;
        check(lensView.position()==Frame.EFFECT_BYTES && lensView.getFloat(lens)==2f
                && lensView.getFloat(lens+4)==1f/128 && lensView.getFloat(lens+8)==1f,"Manual focus GPU layout");
        check(lensConfig.specularBounces()==8 && lensView.getFloat(lens+12)==8f, "Reflection depth with manual focus");
        View.writeEffects(lensView.clear(),cfg);
        check(lensView.getLong(lens)==0 && lensView.getFloat(lens+8)==0 && lensView.getFloat(lens+12)==3f,
                "Reflection depth with focus disabled");
        var defaults=new Properties();
        try(var stream=Checks.class.getResourceAsStream("/voxlumen/default.properties")) { defaults.load(stream); }
        check(defaults.equals(cfg.properties()),"Bundled settings disagree with reset");
        check(cfg.rainPuddles() && cfg.puddleDistance()==32,"Puddles in legacy configs");
        check(!cfg.volumetricFire() && !cfg.enhancedLava(),"Current fire and lava defaults");
        check(cfg.materialMode()==Config.MaterialMode.INTEGRATED && !cfg.labPbr(),"Integrated material defaults");
        check(cfg.parallaxMode()==0 && cfg.parallaxDepth()==30,"Sharp relief by default");
        var relief=new Properties();
        relief.setProperty("labPbr","true");
        check(Config.parse(relief).labPbr(),"Legacy LabPBR enabled");
        relief.setProperty("labPbr","false");
        check(!Config.parse(relief).labPbr(),"Legacy LabPBR disabled");
        relief.setProperty("materialMode","LAB_PBR");
        relief.setProperty("parallaxDepth","-1");
        check(Config.parse(relief).parallaxDepth()==0,"Disable parallax without disabling materials");
        relief.setProperty("parallaxMode","3");
        relief.setProperty("parallaxDepth","75");
        relief.setProperty("oreGlow","200");
        var reliefView=ByteBuffer.allocate(Frame.EFFECT_BYTES);
        var lab=Config.parse(relief);
        check(lab.labPbr() && !lab.properties().containsKey("labPbr"), "Material mode supersedes the old switch");
        View.writeEffects(reliefView,lab);
        check(((reliefView.getInt(0)>>>6)&127)==(1|(50<<1)) && reliefView.getFloat(32)==-1,
                "LabPBR uses clamped relief without integrated ore glow");
        relief.setProperty("materialMode","INTEGRATED");
        var integrated=Config.parse(relief);
        View.writeEffects(reliefView.clear(),integrated);
        check(((reliefView.getInt(0)>>>6)&127)==0 && reliefView.getFloat(32)==1 && integrated.parallaxDepth()==50,
                "Integrated PBR uses ore glow and retains the saved relief depth");
        check(cfg.frameGen()==FrameGen.Backend.OFF && cfg.frameGenMultiplier()==2
                && cfg.reflex()==Reflex.Mode.OFF && cfg.samples()==2 && RuntimeLibraries.requiredFor(cfg).isEmpty()
                && cfg.upscaler()==Upscaler.Backend.NATIVE && cfg.reconstruction()==Reconstruction.NATIVE,
                "Native defaults without vendor libraries");
        var oldProfile = new Properties();
        oldProfile.setProperty("upscaler", "FSR");
        check(Config.parse(oldProfile).reconstruction() == Reconstruction.QUALITY, "Explicit algorithm");
        oldProfile.clear();
        oldProfile.setProperty("reconstruction", "BALANCED");
        check(Config.parse(oldProfile).upscaler() == Upscaler.Backend.DLSS, "Legacy preset-only profile");
        check(!cfg.stageDebug() && !cfg.diagnostics(), "Diagnostics default to off");
        check(cfg.water().equals(new Config.Water(true,107,130,100,2,209,85,100)), "Wave defaults");
        var stillWater=new Properties();
        stillWater.setProperty("waterWaves","false");
        stillWater.setProperty("vanillaWater","true");
        var still=Config.parse(stillWater);
        check(!still.water().enabled() && still.water().vanilla() &&
                (atmosphere(64,1,still,true,false).getInt(Frame.EFFECTS)&Frame.VANILLA_WATER)!=0 &&
                (atmosphere(64,1,cfg,true,false).getInt(Frame.EFFECTS)&Frame.VANILLA_WATER)==0,
                "Animated water material is independent of wave simulation");
        check(cfg.clouds().equals(new Config.Clouds(true,2,40,148,31,1808,1980,100,4,0,0,true,1,24,15,2380,221,false)),
                "Two-layer cloud defaults");
        for (String key : defaults.stringPropertyNames()) {
            var partial = (Properties)defaults.clone();
            partial.remove(key);
            check(Config.parse(partial).equals(cfg),"Missing field did not inherit preset: "+key);
        }
        var explicit = new Properties();
        explicit.setProperty("frameGen","OFF");
        explicit.setProperty("reflex","ON");
        explicit.setProperty("samples","1");
        explicit.setProperty("autoExposure","OFF");
        var manual = Config.parse(explicit);
        check(manual.frameGen()==FrameGen.Backend.OFF && manual.reflex()==Reflex.Mode.ON && manual.samples()==1 &&
                manual.grading().autoExposure()==Config.AutoExposure.OFF && manual.clouds().equals(cfg.clouds()),
                "Existing manual overrides");
        for(int mask=0;mask<4;mask++) {
            var effects=new Properties();
            effects.setProperty("volumetricFire",(mask&1)==0?"true":" false ");
            effects.setProperty("enhancedLava",(mask&2)==0?" true ":"false");
            var settings=Config.parse(effects);
            check(settings.volumetricFire()==((mask&1)==0) && settings.enhancedLava()==((mask&2)==0),
                    "Independent heat settings "+mask);
            check((View.flags(settings)^View.flags(cfg))==((mask^3)<<14),"Heat bits overlap other settings "+mask);
        }
        for (double delta : new double[]{-.1, 0., .004, .016, .033, .1, .2}) {
            int bits = View.fireDelta(delta);
            check((bits & ((1<<23)-1))==0 && (bits & View.RR_MODE_BIT)==0 &&
                    Math.abs((bits>>>23)/4096.-Math.clamp(delta,0.,.1))<.00013, "Frame delta and RR");
        }
        var puddles=new Properties();
        puddles.setProperty("rainPuddles","false");
        puddles.setProperty("puddleDistance","0");
        check(!Config.parse(puddles).rainPuddles() && Config.parse(puddles).puddleDistance()==1 &&
                Config.parse(puddles).water().equals(cfg.water()),"Puddle minimum or independent wave controls");
        puddles.setProperty("puddleDistance","1024");
        check(Config.parse(puddles).puddleDistance()==32,"Puddle maximum");
        var display=ByteBuffer.allocate(3*16).order(ByteOrder.nativeOrder());
        View.writeGrading(display,new Config.Grading(Config.ToneMap.ACES,0,100,100));
        check(display.position()==3*16,"Display parameters ABI");
        for(int i=0;i<display.position();i+=4) check(display.getFloat(i)==0,"Neutral display parameter "+i);
        p.setProperty("autoExposure","OFF");
        p.setProperty("toneMap","unknown");
        p.setProperty("exposureTenths","78");
        p.setProperty("saturation","-32");
        p.setProperty("contrast","155");
        check(Config.parse(p).grading().equals(new Config.Grading(Config.ToneMap.ACES,40,150,0)),"Grading validation");
        p.setProperty("autoExposure","invalid");
        check(Config.parse(p).grading().autoExposure()==Config.AutoExposure.OFF,"Invalid auto exposure");
        p.setProperty("autoExposure"," True ");
        var auto=Config.parse(p);
        check(auto.grading().autoExposure()==Config.AutoExposure.HISTOGRAM,"Boolean auto exposure");
        for(var mode:Config.AutoExposure.values()) {
            p.setProperty("autoExposure"," "+mode.name().toLowerCase(Locale.ROOT)+" ");
            var setting=Config.parse(p);
            check(setting.grading().autoExposure()==mode && (View.flags(setting)^View.flags(cfg))==((mode.ordinal()^cfg.grading().autoExposure().ordinal())<<Frame.EXPOSURE_SHIFT),
                    "Exposure flag interferes with other settings "+mode);
        }
        View.writeGrading(display.clear(),auto.grading());
        check(display.getFloat(4)==15,"Manual +4 EV must still apply in auto mode");
        p.setProperty("autoExposure","OFF");
        p.setProperty("toneMap"," AgX ");
        check(Config.parse(p).grading().toneMap()==Config.ToneMap.AGX,"Case insensitive tone map");
        p.setProperty("temperature","222");
        p.setProperty("tint","-129");
        p.setProperty("hue","-360");
        p.setProperty("vibrance","malformed");
        p.setProperty("shadows"," 114 ");
        p.setProperty("highlights","-500");
        p.setProperty("redGain","300");
        p.setProperty("greenGain","-1");
        p.setProperty("blueGain","");
        check(Config.parse(p).grading().equals(new Config.Grading(Config.ToneMap.AGX,40,150,0,
                100,-100,100,-100,-180,0,200,0,100)),"Color adjustment limits and fallback");
        for(int tilt=-80;tilt<=80;tilt+=5) {
            var noon=View.sunDirection(0,tilt);
            check(Math.abs(noon.length()-1)<1e-6 && noon.y>0 && Math.signum(noon.z)==Math.signum(tilt),"Tilted orbit");
            check(Math.abs(View.sunDirection((float)(Math.PI/2),tilt).y)<1e-6,"Horizon");
            check(noon.dot(View.sunDirection((float)Math.PI,tilt))<-.99999,"Opposite moon");
        }
        check(Reconstruction.ULTRA_PERFORMANCE.estimate(3840, 2160).equals(new RenderSize(1280, 720)), "4K Ultra Performance");
        check(Reconstruction.QUALITY.estimate(3840, 2160).equals(new RenderSize(2560, 1440)), "4K quality");
        check(Reconstruction.PERFORMANCE.estimate(1920, 1080).equals(new RenderSize(960, 540)), "1080p performance");
        check(Reconstruction.NATIVE.estimate(3840, 2160).equals(new RenderSize(3840, 2160)), "4K native");
        expectFailure(() -> Reconstruction.DLAA.estimate(0, 100));
        p.setProperty("dlssUltraPerformance", "true");
        check(Config.parse(p).reconstruction() == Reconstruction.QUALITY && Config.parse(p).upscaler() == Upscaler.Backend.DLSS,
                "Do not force legacy preset");
        p.setProperty("dlssUltraPerformance", "false");
        check(Config.parse(p).reconstruction() == Reconstruction.NATIVE && Config.parse(p).upscaler() == Upscaler.Backend.NATIVE,
                "Retain native setting");
        p.setProperty("waveStrength", "0");
        check(Config.parse(p).water().interactionStrength() == 209, "Missing settings adopt the saved defaults");
        p.setProperty("interactionStrength", "321");
        check(Config.parse(p).water().interactionStrength() == 300 && Config.parse(p).water().strength() == 0, "Wind independence");
        p.setProperty("interactionStrength", "-10");
        check(Config.parse(p).water().interactionStrength() == 0, "Interaction off");
        check(cfg.water().causticStrength()==85 && cfg.water().causticDispersion()==100,"Caustic defaults");
        p.setProperty("causticStrength","-1");
        p.setProperty("causticDispersion","225");
        check(Config.parse(p).water().causticStrength()==0 && Config.parse(p).water().causticDispersion()==200,
                "Caustic minimum and dispersion maximum");
        p.setProperty("causticStrength","110");
        p.setProperty("causticDispersion","-1");
        check(Config.parse(p).water().causticStrength()==100 && Config.parse(p).water().causticDispersion()==0,
                "Caustic maximum and dispersion minimum");
        testModelChoices();
        Path directory = Files.createTempDirectory("vlcheck");
        Path path = directory.resolve("test.properties");
        try {
            var metering=Config.AutoExposure.values();
            var toneMaps=Config.ToneMap.values();
            for (var tone : toneMaps) {
                var properties=cfg.properties();
                properties.setProperty("toneMap", tone.name());
                var graded=Config.parse(properties);
                check(graded.grading().toneMap()==tone && tone.name().equals(graded.properties().getProperty("toneMap")),
                        "Tone map round trip " + tone);
            }
            for (var type : Reconstruction.values()) {
                var upscaler = Upscaler.Backend.values()[type.ordinal() % Upscaler.Backend.values().length];
                var fg = FrameGen.Backend.values()[type.ordinal() % FrameGen.Backend.values().length];
                int mult = 2 + (type.ordinal() % 3);
                var reflex = Reflex.Mode.values()[type.ordinal() % Reflex.Mode.values().length];
                var setting = new Config(upscaler, type, DlssPreset.K, DlssPreset.E, FsrVersion.FSR_2_3,
                        fg, mult, reflex, 1, 4, 3, 7, 5, 512, 4096, true, true,
                        (type.ordinal() & 1) != 0, true, false,
                        (type.ordinal() & 1) == 0, 59, 26, -28, false, 7,
                        (type.ordinal() & 1) == 0, (type.ordinal() & 2) == 0, Config.MaterialMode.values()[type.ordinal() & 1],
                        type.ordinal()&1,17+type.ordinal(),
                        new Config.Volumes(false, 2, 113, 76, 43, 166, 230, 12, 23, 77, 0),
                        new Config.Water(false, 170, 300, 0, 2, 235, 72, 139,true),
                        new Config.Clouds(true, 2, 76, 92, 87, 900, 390, 117, 5, 42, 2, false, 1, 56, 75, 600, 110,true),
                        cfg.effects(), new Config.Lens(true,false,39,126,true,77),
                        new Config.Grading(toneMaps[type.ordinal() % toneMaps.length], metering[type.ordinal() % metering.length], -7, 113, 141,
                                16, -38, -42, 17, 164, 47, 82, 121, 99));
                setting.write(path);
                p.clear();
                try (var r = Files.newBufferedReader(path)) { p.load(r); }
                check(Config.parse(p).equals(setting), "Settings save and reload " + type);
                check(!p.containsKey("strictHud") && !p.containsKey("dlssUltraPerformance") && !p.containsKey("radius"),
                        "No obsolete switches or independent render distance");
                p.setProperty("radius","3");
                check(Config.parse(p).equals(setting),"Legacy radius must not cap vanilla distance");
            }
        } finally { Files.deleteIfExists(path); Files.deleteIfExists(directory); }
    }
    static void testRuntimeLibraries() throws Exception {
        check(NgxLatestProvider.compareSemver("310.9.16", "310.7.0") > 0, "NGX semver major/minor");
        check(NgxLatestProvider.compareSemver("3.8.10", "3.8.10") == 0, "NGX semver equal");
        check(NgxLatestProvider.compareSemver("310.2", "310.10") < 0, "NGX semver numeric compare");
        check(RuntimeLibraries.sourceNames(RuntimeLibraries.Vendor.NVIDIA).size() >= 3, "NVIDIA sources");
        check(RuntimeLibraries.sourceNames(RuntimeLibraries.Vendor.AMD).size() >= 2, "AMD sources");
        Path dir = Files.createTempDirectory("vllibs");
        Path dropDir = Files.createTempDirectory("vldrop");
        try {
            Path bad = dir.resolve("nvngx_dlss.dll");
            check(Ngx.class.getResource("/voxlumen/win64/nvngx_dlss.dll") == null, "No embedded DLSS runtime");
            var p = Config.defaults().properties();
            check(RuntimeLibraries.missingFor(Config.parse(p), dir).isEmpty(), "Native rendering needs no downloads");
            p.setProperty("upscaler", "DLSS");
            for (String mode : List.of("QUALITY", "DLAA")) {
                p.setProperty("reconstruction", mode);
                var missing = RuntimeLibraries.missingFor(Config.parse(p), dir);
                check(missing.equals(List.of(RuntimeLibraries.Pack.DLSS)) &&
                        RuntimeLibraries.missingFiles(missing, dir).equals(List.of("nvngx_dlss.dll")),
                        "Request the SR runtime for " + mode);
            }
            check(!Files.exists(bad), "Checking for DLSS must not install it");
            Files.writeString(bad, "<html>404</html>");
            check(!RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.DLSS, dir), "Invalid DLSS still missing");
            check(Files.readString(bad).equals("<html>404</html>"), "Keep existing manual runtime intact");
            check(!RuntimeLibraries.isValidBinary(bad), "Reject HTML as DLL");
            byte[] fakePe = new byte[32768];
            fakePe[0] = 'M'; fakePe[1] = 'Z';
            Files.write(bad, fakePe);
            check(RuntimeLibraries.isValidBinary(bad), "Accept valid PE binary");
            check(RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.DLSS, dir), "DLSS pack detected");
            check(!RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.DLSS_RR, dir), "DLSS-RR pack missing");
            check(!RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.FSR, dir), "FSR pack missing");

            p.setProperty("upscaler", "DLSS_RR");
            p.setProperty("reconstruction", "QUALITY");
            p.setProperty("frameGen", "FSR_FG");
            var cfg = Config.parse(p);
            var req = RuntimeLibraries.requiredFor(cfg);
            check(req.equals(List.of(RuntimeLibraries.Pack.DLSS_RR, RuntimeLibraries.Pack.FSR_FG)), "Required packs for DLSS-RR + FSR-FG");
            var miss = RuntimeLibraries.missingFor(cfg, dir);
            check(miss.equals(req), "Both DLSS-RR and FSR-FG missing");
            check(RuntimeLibraries.vendorsFor(miss).equals(List.of(RuntimeLibraries.Vendor.NVIDIA, RuntimeLibraries.Vendor.AMD)), "Both vendors detected");

            Path dropValid = dropDir.resolve("nvngx_dlssd.dll");
            Path dropInvalid = dropDir.resolve("random.txt");
            Files.write(dropValid, fakePe);
            Files.writeString(dropInvalid, "not a dll");
            long genBefore = RuntimeLibraries.generation();
            var imported = RuntimeLibraries.importFiles(List.of(dropValid, dropInvalid), dir);
            check(imported.importedCount() == 1 && imported.importedFiles().equals(List.of("nvngx_dlssd.dll")), "Imported valid DLSS-RR DLL");
            check(imported.rejectedFiles().equals(List.of("random.txt")), "Rejected unrecognized dropped file");
            check(RuntimeLibraries.generation() > genBefore, "Import bumped generation");
            check(RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.DLSS_RR, dir), "DLSS-RR installed after import");
            check(RuntimeLibraries.missingFor(cfg, dir).equals(List.of(RuntimeLibraries.Pack.FSR_FG)), "Only FSR-FG remains missing");

            Files.write(dropDir.resolve("amd_fidelityfx_loader_vk.dll"), fakePe);
            Files.write(dropDir.resolve("amd_fidelityfx_framegeneration_vk.dll"), fakePe);
            var nv = RuntimeLibraries.Vendor.NVIDIA;
            var amd = RuntimeLibraries.Vendor.AMD;
            var fsr = RuntimeLibraries.Pack.FSR;
            var fsrFg = RuntimeLibraries.Pack.FSR_FG;
            check(RuntimeLibraries.sourceNames(nv, req).size() == 3 &&
                    RuntimeLibraries.sourceNames(nv, List.of(RuntimeLibraries.Pack.DLSS)).size() == 4,
                    "Only offer sources carrying the selected NVIDIA files");
            check(RuntimeLibraries.sourceNames(amd, List.of(fsr, fsrFg)).size() == 2 &&
                    RuntimeLibraries.missingFiles(List.of(fsr, fsrFg), dir).size() == 3,
                    "Shared FidelityFX loader only listed once");
            check(RuntimeLibraries.importFromPath("\"", List.of(fsr), dir).importedCount() == 0,
                    "Reject incomplete clipboard quote");
            check(RuntimeLibraries.importFromPath(dropValid.toString(), List.of(fsrFg), dir).importedCount() == 0,
                    "Do not install unrelated files or siblings");
            var folderImp = RuntimeLibraries.importFromPath("\"" + dropDir.toString() + "\"", List.of(RuntimeLibraries.Pack.FSR_FG), dir);
            check(folderImp.importedCount() == 2 && RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.FSR_FG, dir), "Folder import installed both FSR-FG DLLs");
            Path renamed = dropDir.resolve("nvngx_dlssg_custom_310.dll");
            Files.write(renamed, fakePe);
            var fgOnly = List.of(RuntimeLibraries.Pack.DLSS_FG);
            check(RuntimeLibraries.importFromPath(bad.toString(), fgOnly, dir).importedCount() == 0,
                    "Never rename DLSS SR as frame generation");
            var renamedImp = RuntimeLibraries.importFromPath("\"" + renamed.toString() + "\"", List.of(RuntimeLibraries.Pack.DLSS_FG), dir);
            check(renamedImp.importedCount() == 1 && RuntimeLibraries.isInstalled(RuntimeLibraries.Pack.DLSS_FG, dir), "Renamed PE imported for single missing DLSS-FG target");
            String selection = "\"" + dropValid + "\"\r\n" + dropValid + "\n" + dropInvalid;
            var clipboard = RuntimeLibraries.importFromPath(selection, req, dir);
            check(clipboard.importedCount() == 1 && clipboard.rejectedFiles().size() == 1,
                    "Clipboard deduplication and mixed feedback");
            var missingPathImp = RuntimeLibraries.importFromPath(dropDir.resolve("does_not_exist.dll").toString(), List.of(RuntimeLibraries.Pack.FSR), dir);
            check(missingPathImp.importedCount() == 0 && !missingPathImp.rejectedFiles().isEmpty(), "Missing local path rejected");
        } finally {
            for (String f : List.of("nvngx_dlss.dll", "nvngx_dlssd.dll", "nvngx_dlssg.dll",
                    "amd_fidelityfx_loader_vk.dll", "amd_fidelityfx_framegeneration_vk.dll")) Files.deleteIfExists(dir.resolve(f));
            for (String f : List.of("nvngx_dlssd.dll", "random.txt", "amd_fidelityfx_loader_vk.dll",
                    "amd_fidelityfx_framegeneration_vk.dll", "nvngx_dlssg_custom_310.dll")) Files.deleteIfExists(dropDir.resolve(f));
            Files.deleteIfExists(dropDir);
            Files.deleteIfExists(dir);
        }
    }
    static void testFrameGenPacer() throws Exception {
        FrameGen.nativeWorld(false, true);
        check(FrameGen.consumeNativeWorld() == FrameGen.NativeFrame.NONE, "Direct frames bypass the native pacer");
        FrameGen.nativeWorld(true, false);
        check(FrameGen.consumeNativeWorld() == FrameGen.NativeFrame.NATIVE, "Spatial fallback keeps native ordering");
        FrameGen.nativeWorld(true, true);
        check(FrameGen.consumeNativeWorld() == FrameGen.NativeFrame.RECONSTRUCTED &&
                FrameGen.consumeNativeWorld() == FrameGen.NativeFrame.NONE, "Consume real reconstruction once");
        long presentedBefore = FrameGen.presentedCount();
        FrameGen.consumeDisplayedGeneratedFrames();
        var timelineVal = new java.util.concurrent.atomic.AtomicLong(0L);
        var presentTimes = java.util.Collections.synchronizedList(new ArrayList<Long>());
        var presentImages = java.util.Collections.synchronizedList(new ArrayList<Integer>());
        var presentIdsSeen = java.util.Collections.synchronizedList(new ArrayList<Long>());
        var framesSeen = java.util.Collections.synchronizedList(new ArrayList<Long>());
        FrameGenPacer.TimelineSync fakeTimeline = new FrameGenPacer.TimelineSync() {
            @Override public void waitValue(long semaphore, long value, long timeoutNs) {
                long deadline = System.nanoTime() + timeoutNs;
                while (timelineVal.get() < value && System.nanoTime() < deadline) {
                    java.util.concurrent.locks.LockSupport.parkNanos(200_000L);
                }
            }
            @Override public boolean isSignaled(long semaphore, long value) {
                return timelineVal.get() >= value;
            }
        };
        try (var order = new FrameGenPacer(fakeTimeline, (sc, image, sem, id, frame) -> true)) {
            for (long period : new long[]{4_000_000L, 17_000_000L}) {
                order.observePresent(true);
                order.updatePresentOrder(period / 2, period);
                check(!order.orderPresentFirst(), "A single stall must not serialize submissions");
                order.updatePresentOrder(period / 5, period);
                order.updatePresentOrder(period / 2, period);
                check(order.orderPresentFirst(), "Repeated stalls require presentation before submission");
                for (int i = 0; i < 3; i++) order.updatePresentOrder(period / 20, period);
                check(order.orderPresentFirst(), "Keep ordering across brief low-cost presents");
                order.updatePresentOrder(period / 20, period);
                check(!order.orderPresentFirst(), "Resume overlapping submits after recovery");
                order.updatePresentOrder(period, period);
                order.updatePresentOrder(period, period);
                order.observePresent(false);
                check(!order.orderPresentFirst(), "Changing presentation paths clears the backlog");
            }
        }
        for (var preference : Reflex.Mode.values()) {
            var dlss = preference == Reflex.Mode.OFF ? Reflex.Mode.ON : preference;
            check(preference.forGenerator(FrameGen.Backend.OFF) == preference, "Standalone Reflex preference");
            check(preference.forGenerator(FrameGen.Backend.DLSS_FG) == dlss, "DLSS FG minimum Reflex mode");
            check(preference.forGenerator(FrameGen.Backend.FSR_FG) == Reflex.Mode.OFF, "FSR FG excludes Reflex");
            for (var fg : FrameGen.Backend.values()) {
                var props = Config.defaults().properties();
                props.setProperty("reflex", preference.name());
                props.setProperty("frameGen", fg.name());
                var config = Config.parse(props);
                check(config.reflex() == preference && config.properties().getProperty("reflex").equals(preference.name()),
                        "Keep the raw preference in presets and configuration");
            }
        }
        // Verify monotonic WSI IDs and the per-present interval used by Reflex
        check(Reflex.presentationId(0L, 3) == 0L, "No WSI id without a claimed Reflex frame");
        check(Reflex.presentationId(2L, 0) > Reflex.presentationId(1L, 3), "4x to 1x WSI ID order");
        check(Reflex.presentationId(3L, 0) > Reflex.presentationId(2L, 0), "1x to 4x WSI ID order");
        check(Reflex.inputWaitNs(10_000_000L, 1_000_000L, 250_000_000L) == 7_000_000L,
                "Host processing consumes part of the FG budget");
        check(Reflex.inputWaitNs(6_000_000L, 7_000_000L, 250_000_000L) == 0L,
                "Never oversleep after a late present");
        check(Reflex.inputWaitNs(0L, 50_000L, 250_000_000L) == 250_000_000L,
                "No GPU timestamp uses the normal timeout");
        check(Reflex.inputWaitNs(900_000_000L, 0L, 250_000_000L) == 250_000_000L, "Bounded wait after stall");
        check(Reflex.driverWaitNs(0) == 50_000_000L, "Bound uncapped Reflex input stalls");
        check(Reflex.driverWaitNs(Reflex.computeMinimumIntervalUs(30)) == 283_334_000L &&
                Reflex.driverWaitNs(Reflex.computeMinimumIntervalUs(1)) == 1_250_000_000L,
                "Preserve the full interval and driver allowance for explicit frame caps");
        check(Reflex.computeMinimumIntervalUs(260) == 0, "Unlimited FPS yields 0us Reflex cap");
        check(Reflex.computeMinimumIntervalUs(120) == 8334, "120 FPS per-present interval at all FG rates");
        check(Reflex.computeMinimumIntervalUs(30) == 33334, "30 FPS AFK per-present interval");

        try (var pacer = new FrameGenPacer(fakeTimeline, (sc, img, sem, pid, frameId) -> {
            presentTimes.add(System.nanoTime());
            presentIdsSeen.add(pid);
            framesSeen.add(frameId);
            presentImages.add(img);
            return true;
        })) {
            // Simulate 2 real frames at ~12 ms cadence with 4x MFG and 1 future batch queued ahead (MAX_SUBMITS_IN_FLIGHT = 2).
            int[] imgs = {0, 1, 2, 3};
            long[] sems = {10, 11, 12, 13};
            long t0 = System.nanoTime();
            pacer.enqueue(1L, imgs, sems, 1L, new long[]{1, 2, 3, 4}, 1L, 4, 3, false);
            long enqueueUs = (System.nanoTime() - t0) / 1000L;
            check(enqueueUs < 50_000L, "enqueue blocked render thread: " + enqueueUs + " us");
            // Queue batch 2 immediately (unsignaled!) just like RenderPearl CPU 1 frame ahead of GPU.
            pacer.enqueue(1L, new int[]{4, 5, 6, 7}, sems, 1L, new long[]{5, 6, 7, 8},
                    2L, 4, 3, false);
            // GPU completes batch 1 -> batch 1 must pace across ~8-11 ms even though batch 2 is already queued!
            check(pacer.ownedImages() == 8, "Both batches initially hold swapchain images");
            timelineVal.set(4L);
            check(pacer.awaitCapacity(4), "Four slots released by natural presentation");
            check(presentImages.size() == 4, "Expected 4 paced presents from batch 1, got " + presentImages.size());
            long batch1SpanMs = (presentTimes.get(3) - presentTimes.get(0)) / 1_000_000L;
            check(batch1SpanMs >= 4L && batch1SpanMs <= 25L, "Batch 1 should be evenly paced, not burst: span=" + batch1SpanMs + "ms");
            check(presentIdsSeen.equals(List.of(1L, 2L, 3L, 4L)), "Batch 1 WSI present IDs mismatch: " + presentIdsSeen);
            check(framesSeen.equals(List.of(1L, 1L, 1L, 1L)), "All paced images share one Reflex frame");
            // GPU completes batch 2 -> pacer finishes batch 2 cleanly
            timelineVal.set(8L);
            pacer.flushAndWait();
            check(presentImages.size() == 8 && pacer.ownedImages() == 0, "Batch 2 did not drain cleanly");
            check(framesSeen.subList(4, 8).equals(List.of(2L, 2L, 2L, 2L)), "Queued batch retains its own frame ID");
            check(presentIdsSeen.subList(4, 8).equals(List.of(5L, 6L, 7L, 8L)), "WSI IDs increase across batches");
            check(FrameGen.presentedCount() - presentedBefore == 8L, "Presented total count mismatch");
            check(FrameGen.consumeDisplayedGeneratedFrames() == 6, "Generated frame count mismatch (expected 3*2=6)");

            // FIFO mode should bypass CPU sleep and present immediately
            presentTimes.clear();
            presentImages.clear();
            long fifoStart = System.nanoTime();
            pacer.enqueue(1L, imgs, sems, 1L, new long[]{9, 10, 11, 12},
                    3L, 4, 3, true);
            pacer.flushAndWait();
            long fifoMs = (System.nanoTime() - fifoStart) / 1_000_000L;
            check(presentImages.size() == 4 && fifoMs < 50L, "FIFO mode delayed unexpectedly: " + fifoMs + "ms");
            check(framesSeen.subList(8, 12).equals(List.of(3L, 3L, 3L, 3L)), "FIFO Reflex grouping");
            check(FrameGen.presentedCount() - presentedBefore == 12L && FrameGen.consumeDisplayedGeneratedFrames() == 3, "FIFO counters mismatch");
            pacer.enqueue(1L, imgs, sems, 0L, sems, 4L, 4, 1, true);
            pacer.flushAndWait();
            check(presentImages.size() == 8 && FrameGen.presentedCount() - presentedBefore == 14L
                    && FrameGen.consumeDisplayedGeneratedFrames() == 1, "Duplicate fallback images do not count");
        }
        try (var pacer = new FrameGenPacer(fakeTimeline, (sc, img, sem, pid, frameId) -> img != 0)) {
            long before = FrameGen.presentedCount();
            pacer.enqueue(1L, new int[]{0, 1}, new long[2], 0L, new long[2], 0L, 2, 1, true);
            pacer.flushAndWait();
            check(!pacer.hasPending() && FrameGen.presentedCount() == before + 1
                    && FrameGen.consumeDisplayedGeneratedFrames() == 0, "Rejected present did not inflate FPS");
        }
        try (var pacer = new FrameGenPacer(fakeTimeline, (sc, img, sem, pid, frameId) -> {
            if (img == 1) throw new IllegalStateException("Simulated presentation exception");
            return true;
        })) {
            long before = FrameGen.presentedCount();
            pacer.enqueue(1L, new int[]{0, 1, 2, 3}, new long[4], 0L, new long[4], 0L, 4, 3, true);
            pacer.flushAndWait();
            check(!pacer.hasPending() && pacer.ownedImages() == 0 && pacer.takeFailure() && !pacer.takeFailure(),
                    "Interrupted presentation did not release its remaining acquisition budget");
            check(FrameGen.presentedCount() == before + 1 && FrameGen.consumeDisplayedGeneratedFrames() == 1,
                    "Count only completed presents after a callback exception");
        }
        checkPresentHandoff(false);
        checkPresentHandoff(true);
        System.out.println("  FrameGenPacer & Reflex: non-blocking enqueue, native handoff, trimmed-mean pacing, monotonic present IDs, FIFO & FPS counters passed");
    }

    private static void checkPresentHandoff(boolean acquired) throws InterruptedException {
        var ready = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var completion = new FrameGenPacer.TimelineSync() {
            @Override public void waitValue(long sem,long value,long timeout) {
                if(sem!=42 || value!=9)throw new AssertionError("Unexpected native completion");
                ready.countDown();
                try { release.await(2,java.util.concurrent.TimeUnit.SECONDS); }
                catch(InterruptedException e){throw new AssertionError(e);}
            }
            @Override public boolean isSignaled(long sem,long value) { return release.getCount()==0; }
        };
        if (acquired) {
            // A fast acquire can finish even before the worker sees its batch.
            // It must not then wait for an obsolete GPU timeline or count a generated frame.
            try (var pacer = new FrameGenPacer(completion,(sc,img,sem,pid,id)->img==3 && sem==11)) {
                long before=FrameGen.presentedCount();
                pacer.nativeAcquired(8, false);
                pacer.enqueue(1L,new int[]{3},new long[]{11},42,new long[]{8},5,1,0,false);
                check(pacer.awaitCapacity(0) && !pacer.takeFailure() && ready.getCount()==1 &&
                        FrameGen.presentedCount()==before+1,"Acquisition handoff before presentation");
            }
        }
        long prior=FrameGen.presentedCount();
        var finish = new java.util.concurrent.CountDownLatch(1);
        var presenting = new java.util.concurrent.CountDownLatch(1);
        try(var pacer=new FrameGenPacer(completion,(sc,img,sem,pid,id)->{
            presenting.countDown();
            try { finish.await(2,java.util.concurrent.TimeUnit.SECONDS); }
            catch(InterruptedException e){throw new AssertionError(e);}
            return img==3 && sem==11;
        })){
            if (acquired) pacer.nativeAcquired(9, true);
            pacer.enqueue(1L,new int[]{3},new long[]{11},42,new long[]{9},5,1,0,false);
            try {
                check(ready.await(1,java.util.concurrent.TimeUnit.SECONDS) && pacer.ownedImages()==1 &&
                        FrameGen.presentedCount()==prior,
                        acquired ? "Reconstructed frame waits outside WSI after acquire" : "Native frame waits for graphics");
                release.countDown();
                check(presenting.await(1,java.util.concurrent.TimeUnit.SECONDS) && pacer.ownedImages()==1 &&
                        FrameGen.presentedCount()==prior,"Image stays with the pacer until presentation returns");
            } finally { release.countDown(); finish.countDown(); }
            pacer.flushAndWait();
            check(!pacer.takeFailure() && pacer.ownedImages()==0 && FrameGen.presentedCount()==prior+1 &&
                    FrameGen.consumeDisplayedGeneratedFrames()==0,"One native present and no generated frames");
        }
    }

    static void testCameraMatrices() {
        var view = new View(new net.minecraft.world.phys.Vec3(10, 64, -5),
                new org.joml.Vector3f(1, 0, 0), new org.joml.Vector3f(0, 1, 0), new org.joml.Vector3f(0, 0, -1),
                1.2f, .675f, 0, 0, new RenderSize(1280, 720), CameraMedium.AIR, 0f);
        float[] w2v = new float[16], v2c = new float[16], fg = new float[64];
        view.writeWorldToView(w2v, 0);
        view.writeViewToClip(v2c, 0);
        check(w2v[0] == 1 && w2v[5] == 1 && w2v[10] == 1 && w2v[15] == 1, "Identity world-to-view");
        check(Math.abs(v2c[0] - 1f / 1.2f) < 1e-6 && Math.abs(v2c[5] - 1f / .675f) < 1e-6 && v2c[11] == -1f && v2c[14] == View.NEAR, "Reversed-Z projection");
        view.writeFgMatrices(view, fg);
        for (int off : new int[]{32, 48}) for (int r = 0; r < 4; r++) for (int c = 0; c < 4; c++) {
            float expected = r == c ? 1f : 0f;
            check(Math.abs(fg[off + c * 4 + r] - expected) < 1e-5, "Stationary FG matrix at " + off + " (" + r + "," + c + ")");
        }
    }
    static void testFeatures() {
        int compute = org.lwjgl.vulkan.VK12.VK_QUEUE_COMPUTE_BIT;
        int graphics = compute | org.lwjgl.vulkan.VK12.VK_QUEUE_GRAPHICS_BIT;
        check(PresentQueue.score(compute, 1, 8) > PresentQueue.score(graphics, 1, 16), "Prefer spare compute queue");
        check(PresentQueue.score(graphics, 2, 3) > 0, "Spare graphics queue");
        check(PresentQueue.score(graphics, 1, 1) == 0 && PresentQueue.score(compute, 2, 1) == 0,
                "No spare queue, preserve RenderPearl setup");
        check(PresentQueue.score(org.lwjgl.vulkan.VK12.VK_QUEUE_TRANSFER_BIT, 1, 2) == 0
                && PresentQueue.score(compute, 0, 2) == 0, "Only extend existing graphics or compute queues");
        var sr = Features.dlss();
        check(sr.features().size() == 3 && sr.extensions().size() == 4, "DLSS Vulkan capabilities");
        var fg = Features.dlssFg();
        check(fg.features().size() == 1 && fg.extensions().containsAll(
                Set.of("VK_NV_optical_flow", "VK_KHR_format_feature_flags2")), "DLSS-FG capabilities");
        var reflex = Features.reflex();
        check(reflex.features().size() == 1 && reflex.extensions().contains("VK_NV_low_latency2")
                && reflex.extensions().contains("VK_KHR_present_id"), "Reflex capabilities");
        var fsr = Features.fsr();
        check(fsr.features().size() == 5 && fsr.extensions().contains("VK_KHR_format_feature_flags2"),
                "FSR Vulkan capabilities");
        var fsr4 = Features.fsr4();
        check(fsr4.features().size() == 3 && fsr4.extensions().size() == 2, "FSR4 Vulkan capabilities");
        try (var stack = MemoryStack.stackPush()) {
            var root = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
            for (var f : sr.features()) f.set(root, true, stack);
            for (var f : fsr.features()) f.set(root, true, stack);
            check(root.features().shaderStorageImageExtendedFormats() &&
                    root.features().shaderStorageImageWriteWithoutFormat(), "NGX/FSR image features");
        }
        var set = Features.rayQueries();
        check(set.features().size() == 4 && set.extensions().size() == 3, "RT features");
        try (var stack = MemoryStack.stackPush()) {
            var root = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
            for (var f : set.features()) f.set(root, true, stack);
            for (var f : set.features()) check(f.get(root), "Missing pNext feature " + f);
        }
    }
    private static void testBuildInfo() {
        int base = 17, water = Geometry.GLASS | Geometry.WATER;
        var mesh = ByteBuffer.allocate(base + 4 * Geometry.QUAD);
        for (int i = 0; i < 4; i++) {
            int m = base + i * Geometry.QUAD + 24;
            mesh.putInt(m, water).putInt(m + 2 * Geometry.STRIDE, water);
        }
        check(ShadowCasters.prefix(mesh, base, 4, 0) == 0 && ShadowCasters.prefix(mesh, base, 4, 2) == 2,
                "Only non-opaque water can be omitted from shadow queries");
        check(ShadowCasters.onlyWater(mesh, base, 4, 0) && ShadowCasters.onlyWater(mesh, base, 4, 2)
                && !ShadowCasters.onlyWater(mesh, base, 4, 4), "Require a nonempty water suffix");
        for (int corner : new int[]{0, 2}) {
            int m = base + 2 * Geometry.QUAD + 24 + corner * Geometry.STRIDE;
            check(ShadowCasters.onlyWater(mesh.putInt(m, water | 0xf0 << 12), base, 4, 2), "Allow liquid skylight");
            for (int extra : new int[]{Geometry.SEALED, Geometry.DYNAMIC, Geometry.CUTOUT, Geometry.ICE, 1 << Geometry.EMISSION})
                check(!ShadowCasters.onlyWater(mesh.putInt(m, water | extra), base, 4, 2), "Keep complex water programmable");
            check(!ShadowCasters.onlyWater(mesh.putInt(m, Geometry.GLASS), base, 4, 2), "Keep glass programmable");
            for (int material : new int[]{Geometry.GLASS, Geometry.GLASS | Geometry.ICE, Geometry.FIRE_VOLUME,
                    water | 1 << Geometry.GLASS_COLOR, Geometry.GLASS | Geometry.SEALED | 17 << Geometry.GLASS_COLOR})
                check(ShadowCasters.prefix(mesh.putInt(m, material), base, 4, 0) == 0, "Transparent shadow suffix");
            for (int material : new int[]{0, Geometry.CUTOUT, Geometry.GLASS | 1 << Geometry.GLASS_COLOR,
                    Geometry.GLASS | 17 << Geometry.GLASS_COLOR, Geometry.GLASS | Geometry.DYNAMIC,
                    Geometry.FIRE_VOLUME | Geometry.GRASS_BASE | Geometry.GRASS_OVERLAY})
                check(ShadowCasters.prefix(mesh.putInt(m, material), base, 4, 0) == 3, "Lost a caster or its ID");
            mesh.putInt(m, water);
        }
        try (var stack = MemoryStack.stackPush()) {
            var instances = stack.calloc(128);
            Accel.writeInstance(instances.position(64), 131, 9, 0x123400L, 1, 2, 3);
            int original = instances.getInt(116);
            Accel.forceOpaque(instances, 1);
            check(instances.getInt(116) == (original | org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_FORCE_OPAQUE_BIT_KHR << 24)
                    && instances.getInt(52) == 0 && instances.getInt(112) == (9 << 24 | 131)
                    && instances.getLong(120) == 0x123400L && instances.position() == 128, "Preserve TLAS identity and culling");
            long indices = 0x124000L, vertices = 0x288000L;
            for (int i = 0; i < 32; i++) {
                int quads = 128 + i, solid = switch (i % 3) { case 0 -> 0; case 1 -> quads; default -> 16; };
                var b = new Accel.Inputs(stack, false, quads, solid, false, indices);
                b.input(vertices);
                var desc = b.descriptors.get(0);
                check(desc.geometryCount() == (solid == 16 ? 2 : 1), "BLAS geometry count");
                check(desc.pGeometries().remaining() == desc.geometryCount(), "pGeometries");
                int triangles = 0;
                for (int j = 0; j < desc.geometryCount(); j++) {
                    var g = desc.pGeometries().get(j);
                    var tri = g.geometry().triangles();
                    check((g.flags() & 1) == (j == 0 && solid > 0 ? 1 : 0), "Alpha geometry was marked opaque");
                    if ((g.flags() & 1) == 0)
                        check((g.flags() & KHRAccelerationStructure.VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR) != 0,
                                "Repeated glass hits would apply the same tint twice");
                    check(tri.indexData().deviceAddress() == indices + 12L * triangles, "Group index base");
                    check(tri.vertexData().deviceAddress() == vertices && tri.vertexStride() == 28 && tri.maxVertex() == 4 * quads - 1, "Vertex layout");
                    check(b.counts.get(j) == b.ranges.get(j).primitiveCount(), "Khronos build range");
                    triangles += b.counts.get(j);
                }
                check(triangles == 2 * quads, "Wrong primitive total");
            }
            var actors = new Accel.Inputs(stack, false, 4097, 0, false, 256, true);
            var groups = actors.descriptors.get(0).pGeometries();
            check(groups.remaining() == 2 && groups.get(0).flags() == 1 && groups.get(1).flags() == 0,
                    "Classified actors require opaque and cutout groups");
            for (int j = 0; j < 2; j++) {
                var triangles = groups.get(j).geometry().triangles();
                check(triangles.maxVertex() == 4097 * 4 - 1 && actors.counts.get(j) == 4097 * 2
                        && triangles.indexData().deviceAddress() == 256L + j * 4097 * 24L,
                        "Actor index groups must share the same vertex range");
            }
            var top = new Accel.Inputs(stack, true, 0, 0, true, 0);
            top.input(0x334000);
            check(top.counts.get(0) == 0 && top.descriptors.get(0).pGeometries().get(0).geometry()
                    .instances().data().deviceAddress() == 0x334000L, "Empty scene TLAS");
            var desc = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack).sType$Default()
                    .pAccelerationStructures(stack.longs(0x1000));
            check(desc.accelerationStructureCount() == 1, "AS descriptor count");
            expectFailure(() -> new Accel.Inputs(stack, false, 1, 2, false, indices));
            var boxes = new Accel.Inputs(stack, false, 17, 0, true, 0, false, LightVisibility.STRIDE);
            boxes.input(vertices);
            var bounds = boxes.descriptors.get(0).pGeometries().get(0);
            check(bounds.geometryType() == KHRAccelerationStructure.VK_GEOMETRY_TYPE_AABBS_KHR &&
                    bounds.geometry().aabbs().stride() == 32 && bounds.geometry().aabbs().data().deviceAddress() == vertices &&
                    boxes.counts.get(0) == 17 && boxes.ranges.get(0).primitiveCount() == 17, "Shadow AABB layout");
            expectFailure(() -> new Accel.Inputs(stack, false, 1, 0, true, 0, false, 16));
            expectFailure(() -> new Accel.Inputs(stack, false, 1, 0, true, 0, false, 28));
            var data = ByteBuffer.allocate(2 * Geometry.QUAD);
            data.putFloat(0, 64).putFloat(Geometry.QUAD + Geometry.STRIDE * 3 + 8, -3);
            float r = LightVisibility.radius(data, Geometry.QUAD, 1);
            check(r == 11 && LightVisibility.nearby(0, 0, 35, r) && !LightVisibility.nearby(0, 0, 35.1f, r),
                    "Section bounds must include overhanging faces");
            var movers = new MovingCasters();
            var body = ByteBuffer.allocate((MovingCasters.LIMIT + 1) * Geometry.QUAD);
            int sprite = Geometry.DYNAMIC | Geometry.PARTICLE;
            body.putInt(24, sprite).putInt(24 + Geometry.STRIDE * 2, sprite);
            check(movers.collect(body, 1) && movers.count() == 0, "Only ignore fully transparent particles");
            body.putInt(24, Geometry.DYNAMIC).putFloat(0, -.25f).putFloat(Geometry.QUAD + 3*Geometry.STRIDE + 8, .75f);
            check(movers.collect(body, 2) && movers.count() == 1, "Include the casting triangle of a mixed quad");
            var packed = ByteBuffer.allocate(MovingCasters.BYTES);
            movers.write(packed);
            check(packed.position() == 32 && packed.getFloat(0) < -.25f && packed.getFloat(24) > .75f,
                    "Actor bounds enclose the whole group");
            for (int i = 0; i <= MovingCasters.LIMIT; i++)
                for (int j = 0; j < 4; j++) body.putFloat(i*Geometry.QUAD+j*Geometry.STRIDE, 2*i);
            check(movers.collect(body, MovingCasters.LIMIT) && !movers.collect(body, MovingCasters.LIMIT+1),
                    "Too many separate casters require the full actor index");
            check(!movers.collect(body.putFloat(4, Float.NaN), 1), "Invalid actor positions require fallback");
            var eye = new net.minecraft.world.phys.Vec3(-352.5, -41.25, -327.5);
            check(LightVisibility.covers(eye, eye.add(.99,-.99,.99)) &&
                    !LightVisibility.covers(eye, eye.add(0,0,-1)) && !LightVisibility.covers(eye, eye.add(0,1,0)),
                    "Static shadow coverage must stay within the margin on all axes");
        }
    }
    static void testStatistics() {
        FrameStats stats = new FrameStats();
        FrameStats.Snapshot out = null;
        long now = 1;
        for (int i = 0; i <= 1000; i++, now += 5_000_000L) out = stats.sample(now, true, 4000L + i * 4L);
        check(out != null && out.frames() == 1000 && out.fps() == 200 && out.p99Millis() == 5 && out.presentedFps() == 800, "Frame interval statistics");
        stats.sample(now, false, 10000L);
        stats.sample(now, true, 12000L);
        for (int i = 0; i < 500; i++) out = stats.sample(now += 10_000_000L, true, 12000L + (i + 1L) * 2L);
        check(out != null && out.fps() == 100 && out.p99Millis() == 10 && out.presentedFps() == 200,
                "Slow intervals with presentations outside the sample window");
        stats.resetWindow();
        check(stats.sample(now + 9_000_000_000L, true, 50000L) == null, "Mode change starts a fresh interval");
        var timestamps=java.nio.LongBuffer.allocate(FrameStats.QUERIES);
        for(int i=0;i<FrameStats.QUERIES;i++) {
            long tick=(0xffff_ffffL-1000+500_000L*i)&0xffff_ffffL;
            timestamps.put(i,tick);
        }
        stats.observeStages(timestamps,32,2f);
        for(int i=0;i<FrameStats.QUERIES;i++) timestamps.put(i,0);
        stats.observeStages(timestamps,64,1f);
        out=stats.sample(now+14_000_000_000L,true,50300L);
        check(out!=null && out.gpuMean()==7 && out.stages().contains("TRACE=0.5")
                && out.stages().endsWith("FG_INPUT=0.5"), "GPU clock wrap, scale and skipped stages");
        out=stats.sample(now+19_000_000_000L,true,50600L);
        check(out!=null && out.gpuMean()==0 && out.stages().equals("N/A"), "No stale timestamps in the next window");
        int generation=stats.generation();
        stats.observeStages(timestamps,64,1f);
        stats.resetWindow();
        check(generation!=stats.generation(),"Change of preset invalidates in-flight stage statistics");
        for (int i = 0; i < 72; i++) {
            stats.observeGpu((i & 1) == 0 ? .1 : 250);
            check(Reconstruction.ULTRA_PERFORMANCE.estimate(3840, 2160).equals(new RenderSize(1280, 720)), "Fixed SR size");
            check(Reconstruction.NATIVE.jitter(i, 2) == 0 && Reconstruction.NATIVE.jitter(i, 3) == 0, "Steady native camera");
        }
    }
    private static void testLightGrid() {
        var input = new RenderSize(1281,721);
        for (int sites : new int[]{1, 1281*721*3/2, (96<<20)/64}) {
            int bytes = LayeredReflections.bytes(sites);
            int paths = (bytes - LayeredReflections.HEADER) / LayeredReflections.PATH;
            int slots = LayeredReflections.beamSlots(bytes);
            check(bytes <= 128<<20 && paths > 0 && paths < 1<<21, "Bound mirror links and storage");
            int rows = LayeredReflections.faceRows(bytes);
            int faces = rows * LayeredReflections.ROW_SLOTS;
            check(rows >= 0 && 16*faces <= bytes/16 && LayeredReflections.ROW_SLOTS == 128,
                    "Bound shadow rectangle rows and match the light range");
            check(slots > sites && slots < 1<<23 && LayeredReflections.HEADER + 16*(slots+faces) == bytes,
                    "Keep shadow rays disjoint from the candidate rectangles");
        }
        for (int pixels : new int[]{1, 4, 1281*721, 1920*1080}) {
            int slots = pixels*5 + Math.ceilDiv(pixels, 4);
            check(LayeredReflections.fitsDiffuse(slots,pixels) &&
                    !LayeredReflections.fitsDiffuse(slots-1,pixels), "Budget primary surface intervals and beams");
        }
        int normal = LightingWork.reflectionBytes(input,true,false);
        check(LightingWork.reflectionBytes(input,true,true)-normal==64*(1281*721/2),
                "Keep room for additional reflection sites on odd-sized inputs");
        var large = new RenderSize(3840,2160);
        check(LightingWork.indoorBytes(large)==(16<<20) && LightingWork.indoorBytes(input)<normal &&
                LightingWork.indoorBytes(new RenderSize(17,17))-LightingWork.indoorBytes(new RenderSize(16,16))==9*64,
                "Compact indoor queue must retain the table and round up partial groups");
        check(LightingWork.reflectionBytes(large,true,true)==(96<<20) &&
                LightingWork.reflectionBytes(large,false,true)==(64<<20) &&
                LightingWork.reflectionBytes(large,true,false)==(64<<20),"Bound the reflection work buffers");
        var lights=new LightSet();
        var data=ByteBuffer.allocate(Frame.SCENE_BYTES).order(ByteOrder.nativeOrder());
        int start=Frame.HEADER+Frame.MAX_INSTANCES*16;
        for(int turn=0;turn<3;turn++) {
            lights.reset(1,-2049.25,64.5,1024);
            data.position(start);
            for(int i=0;i<80;i++)lights.add(new Geometry.Light(.5f,.5f,.5f,3,1,0,0,63),i%8,0,i/8);
            if(turn!=2)lights.add(new Geometry.Light(.5f,.5f,.5f,4,0,1,0,31),-127,0,-96,41);
            lights.write(data);
            lights.append(data);
            int table=Frame.HEADER+16*data.getInt(Frame.LIGHT_GRID);
            int sources=Frame.HEADER+16*data.getInt(Frame.LIGHT_GRID+4);
            int indices=Frame.HEADER+16*data.getInt(Frame.LIGHT_GRID+8);
            check(sources==start && data.position()%16==0 && data.position()<=start+LightGrid.MAX_BYTES,"Light index boundaries");
            check(LightGrid.eyeCount(data)==80,"Eye section count at a wrapped negative coordinate");
            int end=data.position();
            check(data.getInt(table-4)==LightGrid.largestCell(data) &&
                    LightGrid.reserveScatter(data,end+LightGrid.SCATTER_BYTES-1)==0,
                    "Short scene or stale scatter-cell offset");
            int largest=LightGrid.largestCell(data);
            check(LightGrid.reserveScatter(data,end+LightGrid.SCATTER_BYTES)==end &&
                    data.position()==end && LightGrid.largestCell(data)==largest &&
                    (data.getInt(table-4)>>>8)*16+Frame.HEADER==end,"Scatter cells overlap the scene upload");
            check(!LightingWork.wantCells(data,false) && LightingWork.wantCells(data,true) &&
                    LightingWork.wantCells(data.putFloat(SkyOcclusion.INDEX,1),false),
                    "Crowded underground receivers must not depend on the water projection");
            data.putFloat(SkyOcclusion.INDEX,0);
            // A negative-coordinate corner straddles three section planes. One remote
            // source must reach all eight neighbors even with 80 closer emitters.
            for(int x=-9;x<=-8;x++)for(int y=3;y<=4;y++)for(int z=-7;z<=-6;z++) {
                int range=data.getInt(table+4*LightGrid.cell(x,y,z));
                check((range&255)==(turn==2?0:1),"Stale or missing light at section seam");
                if(turn==2)continue;
                int id=Short.toUnsignedInt(data.getShort(indices+2*(range>>>8)));
                check(id==80 && data.getFloat(sources+32*id)==-126.5f &&
                        data.getInt(sources+32*id+28)==((41<<18)|31),"Light owner or remote position lost");
            }
        }
        lights.reset();
        lights.write(data);
        check(data.getInt(Frame.LIGHT_GRID)==0 && data.getInt(Frame.LIGHT_GRID+12)==0,"Stale light grid");
        data.putLong(Frame.SHADOWS,16);
        check(!Kernels.pretestOpaque(data),"The dense shadow variant requires an indexed light list");
        data.putLong(Frame.SHADOWS,0);
        // A large world can have no section dense enough for direct reuse.
        // Keep the maximum through a cache hit, and shrink it on rebuild.
        for(int near:new int[]{23,24,24,1}) {
            lights.reset();
            for(int i=0;i<81;i++)
                lights.add(new Geometry.Light(.5f,.5f,.5f,3,1,0,0,63),
                        i<near?0:64+32*(i%9),0,i<near?0:64+32*(i/9));
            cellIds(lights,data,0);
            check(LightGrid.largestCell(data)==near,"Incorrect peak receiver count for direct reuse");
            check(LightGrid.eyeCount(data)==near,"Stale or nonlocal light count for shadow acceleration");
            check(LightingWork.dense(data)==(near>=24),"Distant emitters must not start the reflection queue");
            check(!Kernels.pretestOpaque(data),"Opaque pretest needs the shadow index");
            data.putLong(Frame.SHADOWS,16);
            check(Kernels.pretestOpaque(data)==(near>=24),"Opaque pretest uses nearby emitters only");
            data.putLong(Frame.SHADOWS,0);
        }
        testCrowdedLights(lights,data);
        testLightRelabel();
        testStationaryLights();
    }

    private static void testStationaryLights() {
        var cached = new LightSet();
        var reference = new LightSet();
        var a = ByteBuffer.allocate(Frame.HEADER + LightGrid.MAX_BYTES).order(ByteOrder.nativeOrder());
        var b = ByteBuffer.allocate(a.capacity()).order(ByteOrder.nativeOrder());
        var red = new Geometry.Light(.5f,1,.5f,3,1,0,0,0);
        var portal = new Geometry.Light(3,2,1,1,0,0,1,0,true);
        var mutable = new ArrayList<>(Collections.nCopies(96,red));
        mutable.set(0,portal);
        var fixed = List.copyOf(mutable);
        var extra = List.of(red);
        for (int turn = 0; turn < 15; turn++) {
            if (turn == 11) mutable.set(37,portal);
            var input = turn == 10 || turn == 11 ? mutable : fixed;
            for (var set : List.of(cached,reference)) {
                // Include an abandoned frame before returning to the same eye position.
                if (turn == 13) set.reset(1,17,0,0);
                set.reset(turn == 4 ? 0 : 1,turn >= 12 ? 17 : 0,0,0);
                if (turn == 6) set.hand(red);
                if (turn == 8) set.add(portal,5,0,0);
                set.section(set == cached ? input : new ArrayList<>(input),turn == 3 ? 16 : 0,0,0,turn == 5 ? 2 : 1);
                if (turn != 9) set.section(extra,32,0,0,3);
                var target = set == cached ? a : b;
                target.clear().position(Frame.HEADER);
                set.write(target);
                set.append(target);
                target.flip();
            }
            check(a.mismatch(b) == -1, "Stale stationary lights or history signature at turn " + turn);
        }
    }

    private static void testLightRelabel() {
        var retained = new LightSet();
        var warm = ByteBuffer.allocate(Frame.HEADER + LightGrid.MAX_BYTES).order(ByteOrder.nativeOrder());
        var cold = ByteBuffer.allocate(warm.capacity()).order(ByteOrder.nativeOrder());
        var lamp = new Geometry.Light(.5f,.5f,.5f,4,1,.5f,0,63);
        // Adding a remote section shifts IDs in crowded cells that still
        // have exactly the same local and neighboring lights. Also reorder
        // adjacent sections, cross wrapped edges and change the held prefix.
        for (int turn = 0; turn < 7; turn++) {
            var fresh = new LightSet();
            for (var set : List.of(retained, fresh)) {
                set.reset();
                if (turn == 2 || turn == 3) set.hand(lamp);
                if (turn == 1 || turn == 4) set.add(lamp, 320, 0, 0);
                for (int k = 0; k < 12; k++) {
                    int section = turn == 3 ? 11-k : k;
                    int x = (section-6)*16;
                    for (int i = 0; i < 128; i++)
                        set.add(lamp, x+(i&15), (i>>4)-4, (i&7)-4, section);
                }
                if (turn != 5) set.add(lamp, 1023, -513, -1025);
                var target = set == retained ? warm : cold;
                target.clear().position(Frame.HEADER);
                set.write(target);
                set.append(target);
                target.flip();
            }
            check(warm.mismatch(cold) == -1, "Relabeled light grid differs from fresh grid at turn " + turn);
        }
    }
    private static void testCrowdedLights(LightSet lights,ByteBuffer data) {
        var red=new Geometry.Light(.5f,.5f,.5f,4,1,0,0,63);
        var green=new Geometry.Light(.5f,.5f,.5f,4,0,1,0,63);
        // Neighboring emitters intersect the cell but cannot reach its far corner.
        lights.reset();
        for(int i=0;i<128;i++) lights.add(red,23,i%16,i/16);
        lights.add(green,1,1,1);
        int[] ids=cellIds(lights,data,0);
        check(ids.length==128 && Arrays.stream(ids).anyMatch(i->i==128),"Neighbor lights displaced a local lamp");

        lights.reset();
        lights.hand(red);
        for(int z=0;z<16;z++) for(int x=0;x<16;x++) lights.add(green,x,0,z);
        ids=cellIds(lights,data,0);
        check(ids[0]==0 && ids[1]<=3 && ids[127]>253,"Held light or half the lava surface missing");

        // Keep the light in one home section while it crosses the exact
        // 15-block receiver boundary. Empty cells must lose their old ids.
        for(float eye:new float[]{-15.25f,-15f,-14.75f,-14.5f,-15f,-14.5f,
                -15f-2*Math.ulp(15f),-15f+2*Math.ulp(15f),-15f}) {
            lights.reset(1,eye,0,0);
            lights.hand(new Geometry.Light(0,.5f,.5f,4,1,1,1,0));
            for(int i=0;i<64;i++)lights.add(red,80-eye,0,i&15);
            ids=cellIds(lights,data,0);
            check(eye>-15 ? ids.length==1 && ids[0]==0 : ids.length==0,"Moving light crossed a receiver boundary");
        }
        // The first test is safely inside. Repeated sub-milliblock movements
        // must eventually leave the cached footprint, including at a corner.
        for (int i=0; i<=36; i++) {
            float x=-9+(18-i)/2048f;
            lights.reset();
            for(int k=0;k<64;k++)lights.add(red,80,0,k&15);
            lights.add(green,x-.5f,-12.5f,0,42);
            ids=cellIds(lights,data,0);
            check(x>-9 ? ids.length==1 && ids[0]==64 : ids.length==0,"Cached diagonal light drift");
            int source=Frame.HEADER+16*data.getInt(Frame.LIGHT_GRID+4)+64*32;
            check(data.getFloat(source)==x && data.getInt(source+28)==((42<<18)|63),
                    "Light grid must upload the exact position and owner");
        }

        // A single receiver may contain every source before compaction.
        lights.reset();
        lights.section(Collections.nCopies(LightGrid.LIMIT,red),0,0,0,0);
        ids=cellIds(lights,data,0);
        check(ids.length==128 && ids[0]==128 && ids[127]==32640,"Full receiver overflowed its light count");
        check(LightGrid.largestCell(data)==ids.length,"Use the compacted receiver count for direct reuse");

        // A world above the global storage limit must still reach the last sparse section.
        lights.reset();
        var filled=new ArrayList<Geometry.Light>();
        for(int i=0;i<4096;i++) filled.add(new Geometry.Light((i&15)+.5f,((i>>4)&15)+.5f,(i>>8)+.5f,3,1,0,0,63));
        for(int k=0;k<9;k++) lights.section(filled,k*16,0,0,k);
        lights.section(List.of(green),320,0,0,9);
        ids=cellIds(lights,data,20);
        int start=Frame.HEADER+16*data.getInt(Frame.LIGHT_GRID+4);
        check(ids.length==1 && data.getFloat(start+ids[0]*32)==320.5f &&
                data.position()<=Frame.HEADER+LightGrid.MAX_BYTES,"Full grid lost a sparse section");

        var history=new ProgressiveHistory();
        data.putFloat(108,1);
        for(int i=0;i<4;i++) {
            lights.reset();
            lights.hand(new Geometry.Light(i*.005f,0,0,3,1,1,1,0));
            for(int k=0;k<70;k++) lights.add(red,k%10,0,k/10);
            if(i!=3) lights.add(new Geometry.Light(.5f,.5f,.5f,4,0,1,0,i==2?62:63),128,0,0);
            cellIds(lights,data,8);
            check(history.restart(data,0,false)==(i!=1),"Grid history ignored a distant change or tiny hand movement");
        }
    }
    private static int[] cellIds(LightSet lights,ByteBuffer data,int x) {
        data.position(Frame.HEADER);
        lights.write(data);
        lights.append(data);
        int table=Frame.HEADER+16*data.getInt(Frame.LIGHT_GRID);
        int range=data.getInt(table+4*LightGrid.cell(x,0,0));
        int start=Frame.HEADER+16*data.getInt(Frame.LIGHT_GRID+8)+2*(range>>>8);
        int[] ids=new int[range&255];
        for(int i=0;i<ids.length;i++) ids[i]=Short.toUnsignedInt(data.getShort(start+2*i));
        return ids;
    }
    static void testLightSet() {
        var lights = new LightSet();
        var buffer = ByteBuffer.allocate(Frame.HEADER + 16).order(ByteOrder.nativeOrder()).position(Frame.HEADER);
        for (int i = Frame.LIGHTS + 8; i >= 1; i--) lights.add(new Geometry.Light(i * .25f, 0, 0, 3, 1, .5f, 0, 63), 0, 0, 0);
        lights.write(buffer);
        check(buffer.getFloat(Frame.VIEW_BYTES - 4) == Frame.LIGHTS && buffer.position() == Frame.HEADER, "Light count or header");
        for (int i = 0; i < Frame.LIGHTS; i++) check(buffer.getFloat(Frame.VIEW_BYTES + i * 32) <= Frame.LIGHTS * .25f, "Not nearest light");
        lights.reset(); lights.write(buffer);
        check(buffer.getFloat(Frame.VIEW_BYTES - 4) == 0, "Stale light");
        check(LightingWork.unlitRadius(buffer)==0, "Empty light list retained an exclusion radius");
        // A late emitter must shrink the unlit sphere even after filling
        // the fixed list. Cross the 15-block falloff and a 64-block volume.
        for (float distance : new float[]{80, 36, 15.02f, 14}) {
            lights.reset();
            for (int i=0;i<Frame.LIGHTS;i++)
                lights.add(new Geometry.Light(0,0,0,3,1,1,1,0),0,-100-i,0);
            lights.add(new Geometry.Light(0,0,0,3,1,1,1,0),0,-distance,0);
            lights.write(buffer);
            float radius=LightingWork.unlitRadius(buffer);
            check(Math.abs(radius-Math.max(0,distance-15.05f))<.0001f, "Incorrect unlit radius "+distance);
        }
        for (int quality = 0; quality <= 2; quality++) for (int n : new int[]{7, 8, 64})
            for (float radius : new float[]{0, .029f, .03f, .15f}) {
                buffer.putInt(168, quality | (4 << 8)).putFloat(264, radius);
                LightSet.writeCount(buffer, n);
                check((buffer.getInt(Frame.VIEW_BYTES - 8) != 0) == (quality == 2 && n >= 8 && radius >= .03f),
                        "Dense light threshold");
            }
    }
    static void testPortalLights() {
        var pixels=ByteBuffer.wrap(new byte[]{(byte)128,12,-1,127, 0,-1,0,0});
        check(BlockSpriteIndex.portalColor(pixels,1,2)==0x4001ff,"Portal hue or alpha weighting");
        var states=new BlockLights.Emitter[4096];
        states[4095]=new BlockLights.Emitter("nether_portal",11,false);
        var layer=new PackedQuads(new int[]{0x070707,-1,0,0xe8e8e8,-1,0},new int[24],new int[]{Geometry.GLASS});
        BlockLights.bind(states,layer);
        check(Geometry.instanceMaterial(Geometry.GLASS,layer.faces()[0])==Geometry.GLASS,"Portal leaked to another cell");
        int sheet=Geometry.instanceMaterial(Geometry.GLASS,layer.faces()[3]);
        check(sheet==(Geometry.NETHER_PORTAL|Geometry.CUTOUT|11<<8|4095<<12),"Portal became glass or lost its owner");
        check(Geometry.cornerMaterial(sheet,0xf0300010,2)==sheet,"Corner skylight replaced the portal owner");
        var nether=states[4095].finish(4095);
        check(nether.portal() && nether.b()>nether.r() && nether.r()>5*nether.g(),"Nether portal cast");
        var lights=new LightSet();
        var b=ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        for(String name:List.of("end_portal","end_gateway")) {
            var end=new BlockLights.Emitter(name,15,false).finish(0);
            check(end.portal() && end.b()>end.g() && end.g()>end.r(),"End portal cast");
            lights.reset(.5f);
            lights.add(end,0,0,0);
            lights.write(b);
            check(b.getFloat(Frame.VIEW_BYTES+12)==end.intensity()*.5f,"Portal gain ignored");
            lights.reset(0);
            lights.add(end,0,0,0);
            lights.add(nether,-15,-15,-15);
            var torch=BlockLights.source("torch",14,0,0,0,0);
            lights.add(torch,0,0,0);
            lights.write(b);
            check(b.getFloat(Frame.VIEW_BYTES-4)==1 && b.getFloat(Frame.VIEW_BYTES+12)==torch.intensity(),
                    "Disabled portal still emits or affects non-portal lights");
        }
    }
    static void testView() {
        var hud = new OfflineProgress("done", 1024, 1024, false, 0);
        check(hud.opacity(1_000_000_000L)==1 && Math.abs(hud.opacity(1_400_000_000L)-.5)<1e-5
                && hud.opacity(1_800_000_000L)==0, "Completed render fades with wall time");
        check(new OfflineProgress("trace",2,64,false,0).opacity(10_000_000_000L)==1,
                "In-progress render stays visible");
        var out = ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder()).position(Frame.HEADER);
        var data = ByteBuffer.allocate(3 * Geometry.QUAD).order(ByteOrder.nativeOrder());
        int start = Geometry.QUAD, addr = Frame.VIEW_BYTES - 16;
        var view = new View(net.minecraft.world.phys.Vec3.ZERO, new org.joml.Vector3f(0, 0, 1),
                new org.joml.Vector3f(0, 1, 0), new org.joml.Vector3f(1, 0, 0), 1, .8f, .49f, -.49f,
                new RenderSize(641, 399), CameraMedium.AIR, 0);
        for (var medium : CameraMedium.values()) for (float angle : new float[]{.001f, (float) Math.PI, (float) (2 * Math.PI)}) {
            var other = new View(view.eye(), view.right(), view.up(), view.forward(), 1, .8f, 0, 0, view.size(), medium, angle);
            check(view.accepts(other) == (medium == CameraMedium.AIR && angle != (float) Math.PI), "Medium or time change");
            check(view.sameCamera(other) == (medium == CameraMedium.AIR), "Offline camera ignores sampling jitter");
        }
        check(!view.sameCamera(new View(view.eye().add(.0002,0,0), view.right(), view.up(), view.forward(),
                1, .8f, 0, 0, view.size(), view.medium(), 0)), "Offline camera translation");
        check(!view.sameCamera(new View(view.eye(), view.right(), view.up(), view.forward(),
                1, .801f, 0, 0, view.size(), view.medium(), 0)), "Offline camera zoom");
        check(!view.sameCamera(new View(view.eye(), new org.joml.Vector3f(view.right()).rotateY(.0001f),
                view.up(), view.forward(), 1, .8f, 0, 0, view.size(), view.medium(), 0)), "Offline camera rotation");
        data.position(start);
        for (int i = 0; i < 8; i++) {
            float d = 1 + (i & 1);
            data.putFloat(d).putFloat(-.4f * d).putFloat(i < 4 ? .65f * d : -.65f * d);
            data.position(data.position() + Geometry.STRIDE - 12);
            if (i == 3) {
                view.writeHandRange(out, data, 1);
                int x = out.getInt(addr), y = out.getInt(addr + 4);
                check((x & 65535) > 520 && (x & 65535) < 528 && (x >>> 16) > 529 && (x >>> 16) < 535, "Right item range");
                check((y & 65535) > 95 && (y & 65535) < 99 && (y >>> 16) > 100 && (y >>> 16) < 105, "Vertical hand range");
            }
        }
        view.writeHandRange(out, data, 1);
        check((out.getInt(addr) & 65535) < 112 && (out.getInt(addr) >>> 16) > 529, "Both hands");
        for (float depth : new float[]{-.5f, 0, Float.NaN}) {
            data.putFloat(start, depth);
            view.writeHandRange(out, data, 1);
            check(out.getInt(addr) == 641 << 16 && out.getInt(addr + 4) == 399 << 16, "Hand crossing the eye plane");
        }
        view.writeHandRange(out, data.position(start), 1);
        check(out.getLong(addr) == 0 && out.position() == Frame.HEADER && data.position() == start, "Stale hands");
    }
    static void testStateLights() {
        var colors = List.of("white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
                "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black");
        for (int i = 0; i < colors.size(); i++) {
            int flags = Geometry.GLASS | ((i + 1) << Geometry.GLASS_COLOR);
            for (String suffix : List.of("", "_pane", "_pane_top"))
                check(Geometry.glass("block/" + colors.get(i) + "_stained_glass" + suffix) == flags, "Dye " + i + suffix);
        }
        check(Geometry.glass("glass") == Geometry.GLASS && Geometry.glass("spyglass") == 0, "Clear glass");
        check(Geometry.glass("tinted_glass") == (Geometry.GLASS | 17 << 24), "Tinted glass");
        for(String name:List.of("oak_leaves","flowering_azalea_leaves","bamboo_singleleaf",
                "poppy","tall_grass_top","fern","cave_vines","cave_vines_plant","cherry_sapling")) {
            String id="block/"+name;
            int plant=name.endsWith("_leaves") || name.equals("bamboo_singleleaf") ? Geometry.LEAF:Geometry.HERB;
            check(Geometry.material(0,id,0)==plant,"Missing indexed foliage "+id);
            int flags=Geometry.material(Geometry.CUTOUT,id,0);
            check(flags==(plant|Geometry.CUTOUT) && (flags&Geometry.FIRE_KIND)==0 &&
                    Geometry.instanceMaterial(flags,0x80000000)==flags &&
                    Geometry.cornerMaterial(flags,0xf0,0xb,0)==(flags|0xbf0000),"Lost plant or light "+id);
            int dynamic=Geometry.CUTOUT|Geometry.DYNAMIC;
            check(Geometry.material(dynamic,id,0)==dynamic,"Unexpected dynamic plant "+id);
        }
        for(String name:List.of("grass_block_top","cobweb","moss_block","flower_pot","bamboo_stalk"))
            check(Geometry.material(0,"block/"+name,0)==0,"False plant "+name);
        for(String name:List.of("polished_deepslate","polished_blackstone_bricks","polished_basalt",
                "polished_unknown","iron_ore","copper_ore","copper_bulb","redstone_block","lapis_block",
                "not_iron_block","custom_gold_block","wool","stone","oak_planks"))
            check(Geometry.material(0,"block/"+name,0)==0,"False reflection on "+name);
        for(String name:List.of("diamond_block","emerald_block","amethyst_block","amethyst_cluster","budding_amethyst",
                "small_amethyst_bud","medium_amethyst_bud","large_amethyst_bud","polished_tuff",
                "polished_blackstone","polished_granite","polished_andesite","polished_diorite",
                "calcite_pillar_side","polished_calcite","polished_calcite_bricks"))
            check((Geometry.material(0,"block/"+name,0)&(Geometry.METAL|Geometry.FINISH))==Geometry.FINISH,
                    "Dielectric "+name);
        for(String name:List.of("iron_block","gold_block","golden_dandelion","raw_iron_block","netherite_block","iron_bars",
                "anvil","iron_chain","iron_trapdoor","iron_door_top","hopper_inside","cauldron_top",
                "bell_side","heavy_core")) {
            int finish=Geometry.material(0,"block/"+name,0);
            check((finish&(Geometry.METAL|Geometry.FINISH))==(Geometry.METAL|Geometry.FINISH)
                    && (finish&Geometry.GRATE)!=Geometry.GRATE,"Metal "+name);
            check(Geometry.instanceMaterial(finish,0x80000000)==finish &&
                    Geometry.cornerMaterial(finish,0xf0,0xb,0)==(finish|0xbf0000),"Lost finish or light on "+name);
        }
        int stage=0;
        for(String prefix:List.of("","exposed_","weathered_","oxidized_")) {
            int grate=Geometry.GRATE|Geometry.METAL|stage<<24;
            int copper=Geometry.material(0,"block/"+prefix+(stage==0?"copper_block":"copper"),0);
            check(Geometry.material(0,"block/"+prefix+"copper_grate",0)==grate,"Packed grate "+prefix);
            check(Geometry.material(Geometry.CUTOUT,"block/"+prefix+"copper_grate",0)==(Geometry.CUTOUT|grate),
                    "One-sided copper grate "+prefix);
            int hand=Geometry.CUTOUT|Geometry.DYNAMIC|Geometry.HAND;
            check(Geometry.material(hand,"block/"+prefix+"copper_grate",0)==(hand|grate),"Held grate "+prefix);
            for(String sprite:List.of("cut_copper","chiseled_copper","copper_bars","copper_door_bottom","lightning_rod"))
                check(copper==Geometry.material(0,"block/waxed_"+prefix+sprite,0) &&
                        copper==(Geometry.FINISH|Geometry.METAL|(22-5*stage)<<24),"Copper finish "+prefix+sprite);
            stage++;
        }
        int[] corners = new int[24];
        for (int i = 0; i < 4; i++) {
            corners[6 * i] = Float.floatToIntBits(i == 0 || i == 3 ? .15f : .35f);
            corners[6 * i + 1] = Float.floatToIntBits(i < 2 ? .1f : .6f);
            corners[6 * i + 2] = Float.floatToIntBits(.75f);
        }
        int model = Geometry.material(Geometry.CUTOUT, "block/torch", 0);
        var layer = new PackedQuads(new int[]{0x070707, -1, 0, 0xe8e8e8, -1, 0}, corners, new int[]{model});
        for (var id : List.of("torch","wall_torch","soul_torch","soul_wall_torch","redstone_torch",
                "redstone_wall_torch","copper_torch","copper_wall_torch","lantern","candle")) {
            var source=BlockLights.source(id,14,0,0,0,0);
            float gain=id.equals("torch") || id.equals("wall_torch") ? .82f : 1f;
            check(Math.abs(source.intensity()-14*14*.026f*gain)<.00001f,"Emitter power " + id);
        }
        var flame=BlockLights.source("torch",14,0,0,0,0);
        check(flame.equals(BlockLights.source("wall_torch",14,0,0,0,0)) &&
                flame.r()>2*flame.g() && flame.g()>3*flame.b(), "Warm torch irradiance");
        check(BlockLights.color("lantern")>BlockLights.color("torch") &&
                BlockLights.color("torch")>BlockLights.color("white_candle"), "Flame color order");
        check(BlockLights.color("soul_lantern")==0x42ceff && BlockLights.color("redstone_torch")==0xff2714 &&
                BlockLights.color("copper_wall_torch")==0x42ffb8, "Colored light variants");
        for (var id : List.of("torch", "soul_wall_torch", "lantern", "soul_lantern", "candle", "campfire", "end_rod")) {
            var states = new BlockLights.Emitter[4096];
            states[4095] = new BlockLights.Emitter(id, 10, false);
            BlockLights.bind(states, layer);
            var l = states[4095].finish(4095);
            float y = switch (id) {
                case "torch" -> .72f;
                case "soul_wall_torch" -> .91f;
                case "lantern", "soul_lantern" -> .42f;
                case "candle" -> .645f;
                case "campfire" -> .48f;
                default -> .35f;
            };
            check(l.mask() == 0 && Math.abs(l.y() - 15 - y) < .00001f && l.x() == 15.25f && l.z() == 15.75f, "Partial source " + id);
            check(Geometry.instanceMaterial(model, layer.faces()[0]) == Geometry.CUTOUT, "Shared unlit face");
            check(Geometry.instanceMaterial(model, layer.faces()[3]) == (Geometry.CUTOUT | Geometry.TORCH | 10 << 8 | 4095 << 12), "Shared lit face");
            if (id.startsWith("soul")) check(l.b() > l.r(), "Soul color");
        }
        BlockLights.bind(null, layer);
        check(Geometry.instanceMaterial(model, layer.faces()[3]) == Geometry.CUTOUT, "Stale emission after off");
        check(new BlockLights.Emitter("light", 7, false).finish(0) != null, "Invisible light");
        check(new BlockLights.Emitter("glowstone", 15, true).finish(0) == null, "Fully buried light");
        // A fruit-bearing face still needs both its light owner and the
        // foliage's corner lighting. An unlit instance can share its model.
        var leaves=corners.clone();
        for(int k=0;k<4;k++) {
            leaves[6*k+2]=leaves[6*k];
            leaves[6*k+5]=0xff643219;
        }
        for(String name:List.of("cave_vines","cave_vines_plant")) {
            int fruit=Geometry.material(Geometry.CUTOUT,"block/"+name+"_lit",0);
            var vines=new PackedQuads(layer.faces().clone(),leaves.clone(),new int[]{fruit},
                    new int[]{0,0xf0a05000},new short[]{0,0x369c});
            var states=new BlockLights.Emitter[4096];
            states[4095]=new BlockLights.Emitter(name,14,false);
            BlockLights.bind(states,vines);
            var pair=BlockLights.finish(states);
            var center=states[4095].finish(4095);
            check(pair.size()==2 && pair.getFirst().x()<center.x() && pair.getLast().x()>center.x()
                    && (int)pair.getFirst().x()==15 && (int)pair.getLast().x()==15
                    && pair.getFirst().intensity()+pair.getLast().intensity()==center.intensity(),"Vine light coverage");
            var quad=ByteBuffer.allocate(2*Geometry.QUAD);
            vines.write(quad);
            check(quad.getInt(24)==Geometry.CUTOUT,"Bare vine inherited fruit light");
            for(int k=0;k<4;k++) {
                int offset=Geometry.QUAD+k*Geometry.STRIDE;
                check(quad.getInt(offset+24)==(fruit|Geometry.VINE_LIGHT|14<<8|4095<<12) &&
                        quad.getInt(offset+20)==(0x643219|(5*k<<28)|((12-3*k)<<24)),"Fruit corner light and owner");
            }
            vines.corners()[5]=0x80643219;
            vines.writeQuad(quad.clear(),1,Geometry.IDENTITY);
            check(quad.getInt(20)==0x80643219 && (quad.getInt(24)&Geometry.VINE_LIGHT)==0,
                    "Custom vine alpha must retain coverage");
        }
        // A pack can share the same sprite between ordinary foliage and a luminous patch.
        var lichen=new BlockLights.Emitter[4096];
        lichen[4095]=new BlockLights.Emitter("glow_lichen",7,false);
        layer.materials()[0]=Geometry.CUTOUT;
        BlockLights.bind(lichen,layer);
        int tag=Geometry.CUTOUT|Geometry.LICHEN;
        check(Geometry.instanceMaterial(Geometry.CUTOUT,layer.faces()[0])==Geometry.CUTOUT &&
                Geometry.instanceMaterial(Geometry.CUTOUT,layer.faces()[3])==(tag|7<<8|4095<<12),
                "Per-instance lichen on a shared sprite");
        check(Geometry.material(Geometry.CUTOUT|Geometry.DYNAMIC,"block/glow_lichen",7)==
                (tag|Geometry.DYNAMIC|7<<8),"Lichen sprite on a dynamic face");
        // Two bright dots, a dark stem and a transparent white pixel on a mirrored face.
        var rgba=ByteBuffer.allocate(4*4*4);
        rgba.putInt(0,0xaeaf8cff).putInt(4,0x739285ff).putInt(8,0xffffff00).putInt(60,0xaeaf8cff);
        var pattern=new LichenLights(rgba,4,4,4,4,.25f,.25f,.5f,.5f);
        for(int i=0;i<4;i++) {
            float x=i==1 || i==2?1:0,y=i<2?0:1;
            corners[i*6]=Float.floatToIntBits(x);
            corners[i*6+1]=Float.floatToIntBits(y);
            corners[i*6+2]=0;
            corners[i*6+3]=Float.floatToIntBits(.5f-x*.25f);
            corners[i*6+4]=Float.floatToIntBits(.25f+y*.25f);
        }
        check(pattern.project(lichen[4095],layer,0,4095) && pattern.project(lichen[4095],layer,0,4095),
                "Lichen face mapping");
        var tips=BlockLights.finish(lichen);
        check(tips.size()==2 && tips.getFirst().x()==15.875f && tips.getFirst().y()==15.125f &&
                tips.getLast().x()==15.125f && tips.getLast().y()==15.875f,"Flipped UVs or duplicate lichen faces");
        for(int i=0;i<4;i++)corners[6*i+2]=Float.floatToIntBits(1);
        check(pattern.project(lichen[4095],layer,0,4095) && BlockLights.finish(lichen).size()==4 &&
                tips.getFirst().z()==15+1f/32 && lichen[4095].tips.getLast().z()==16-1f/32,
                "Opposite lichen faces must light their own supporting planes");
        layer.materials()[0]=Geometry.GLASS|Geometry.WATER;
        BlockLights.bind(lichen,layer);
        check(Geometry.instanceMaterial(layer.materials()[0],layer.faces()[3])==(Geometry.GLASS|Geometry.WATER),
                "Waterlogged lichen must not light the liquid quad");
        var patch=BlockLights.source("glow_lichen",7,0,0,0,0);
        check(tips.getFirst().intensity()+tips.getLast().intensity()==patch.intensity(),"Lichen face power");
        var pickle=BlockLights.source("sea_pickle",7,0,0,0,0);
        check(patch.intensity()>0 && patch.intensity()<pickle.intensity()*.3f &&
                patch.r()>pickle.r() && patch.g()>patch.r(),"Lichen coverage or tint");
        var set = new LightSet();
        var scene = ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        var held = new HeldLights.Hand();
        held.name = "soul_torch"; held.level = 10;
        held.center.set(.4f, -.6f, -1);
        held.clampToEye();
        check(Math.abs(held.center.length() - .25f) < 1e-5, "Held light went through wall");
        held.addTo(set);
        set.add(BlockLights.source("torch", 14, 15.5f, 15.5f, 15.5f, 0), -15, -15, -15, Frame.MAX_INSTANCES - 3);
        set.write(scene);
        check(scene.getInt(Frame.VIEW_BYTES + 28) >>> 6 == 0x3ffffff, "Held owner sentinel");
        check(scene.getInt(Frame.VIEW_BYTES + 60) >>> 6 == ((Frame.MAX_INSTANCES - 3) << 12 | 4095), "Last terrain owner");
        held.clear();
        set.reset(); held.addTo(set); set.write(scene);
        check(scene.getFloat(Frame.VIEW_BYTES - 4) == 0 && held.center.lengthSquared() == 0, "Empty hand retained light");
        System.out.println("  State light PASS: shared models, partial blocks, invisible light, hand bounds, 16 dyes");
    }
    static void testShaders() throws Exception {
        for (String name : List.of("coverage", "refresh", "atmosphere", "clouds", "fog", "volumetric", "volume_sites", "volume_light", "trace", "trace_native", "trace_orbit", "trace_rr", "air_primary", "air_primary_native", "shore", "shore_rr", "shore_native", "shore_dense", "reflection_light", "torch", "indirect", "indirect_rr", "indirect_native", "indirect_open", "indirect_open_dense", "indirect_gi", "local", "resolve", "progressive", "lod_mesh", "exposure", "precipitation",
                "shadow_bounds", "shadow_mark", "shadow_visibility", "indirect_cells", "reflection_cells", "reflection_order",
                    "trace_layers", "trace_sheltered", "trace_mirror", "mirror_links", "beam_list", "beam_light", "reflection_gather", "indirect_beams", "scatter_cells",
                "offline_resolve", "glare_source", "glare", "autofocus", "dof_reduce", "dof_blur", "dof_finish",
                "upscale", "stage_debug", "sr_prepare", "rr_prepare", "sr_finish", "native_finish", "nrd_prepare", "nrd_finish",
                "fg_flip", "wind", "water_contact", "water_step", "water_wake", "water_normals", "water_light", "water_focus", "water_filter", "water_volume", "water_volume_grid")) {
            byte[] bytes;
            try (var stream = Checks.class.getResourceAsStream("/voxlumen/" + name + ".spv")) {
                bytes = Objects.requireNonNull(stream, name).readAllBytes();
            }
            IntBuffer w = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            check(bytes.length % 4 == 0 && w.get(0) == 0x07230203 && w.get(1) == 0x10500, "Not SPIR-V 1.5");
            boolean ray = false, compute = false, local = false, traceOp = false, stride = false;
            Set<Integer> bindings = new HashSet<>(), offsets = new HashSet<>();
            Map<Integer, Integer> descriptorSets = new HashMap<>(), descriptorSlots = new HashMap<>();
            for (int i = 5; i < w.limit();) {
                int op = w.get(i) & 65535, words = w.get(i) >>> 16;
                if (words < 1 || words + i > w.limit()) throw new AssertionError("Bad SPIR-V instruction");
                if (op == 17 && w.get(i + 1) == 4472) ray = true;
                if (op == 4473) traceOp = true;
                if (op == 15 && w.get(i + 1) == 5) compute = true;
                if (op == 16 && w.get(i + 2) == 17 && w.get(i + 3) == 8 && w.get(i + 4) == 8 && w.get(i + 5) == 1) local = true;
                if (op == 71 && w.get(i + 2) == 33) {
                    bindings.add(w.get(i + 3));
                    descriptorSlots.put(w.get(i + 1), w.get(i + 3));
                }
                if (op == 71 && w.get(i + 2) == 34) descriptorSets.put(w.get(i + 1), w.get(i + 3));
                if (op == 71 && w.get(i + 2) == 6 && w.get(i + 3) == Geometry.STRIDE) stride = true;
                if (op == 72 && w.get(i + 3) == 35) offsets.add(w.get(i + 4));
                i += words;
            }
            check(compute && local, name + " dispatch shape");
            if (name.equals("rr_prepare")) {
                Set<Integer> inputs = new HashSet<>();
                descriptorSlots.forEach((id, slot) -> {
                    if (descriptorSets.getOrDefault(id, -1) == 1) inputs.add(slot);
                });
                check(inputs.equals(Set.of(0, 1, 2, 4, 5, 6, 7, 8)), "RR guide and frame motion layout");
            }
            check(ray == Set.of("trace", "trace_native", "trace_orbit", "trace_rr", "trace_layers", "trace_sheltered", "trace_mirror",
                    "beam_light", "reflection_gather", "indirect_beams", "air_primary", "air_primary_native", "shore", "shore_rr", "shore_native", "shore_dense", "reflection_light", "torch",
                    "shadow_visibility", "indirect_cells", "reflection_cells", "indirect", "indirect_rr", "indirect_native", "indirect_open", "indirect_open_dense", "indirect_gi", "local",
                    "volumetric", "volume_sites", "volume_light", "water_volume", "water_volume_grid", "water_light", "water_contact")
                    .contains(name) && traceOp == ray, "Missing or misplaced hardware ray query in " + name);
            var expected = switch (name) {
                case "atmosphere" -> Set.of(1, 9);
                case "coverage" -> Set.of(2, 3, 4);
                case "refresh" -> Set.of(1, 4, 5);
                case "clouds", "fog" -> Set.of(1, 9, 10, 11);
                case "trace", "trace_native", "trace_orbit" -> Set.of(0, 1, 2, 3, 4, 5, 6, 8, 9, 10, 11, 12, 13);
                case "mirror_links" -> Set.of(1, 4, 8);
                case "beam_list" -> Set.of(1, 6, 13);
                case "beam_light" -> Set.of(0, 1, 2, 3, 6, 13);
                case "trace_mirror" -> Set.of(0, 1, 2, 3, 4, 9, 10, 11, 12);
                case "trace_rr", "trace_layers", "trace_sheltered", "shore", "shore_rr", "shore_native", "shore_dense" -> Set.of(0, 1, 2, 3, 4, 6, 8, 9, 10, 11, 12, 13);
                case "torch" -> Set.of(0, 1, 2, 3, 4, 8, 9, 10, 11, 12);
                case "air_primary", "air_primary_native" -> Set.of(0, 1, 2, 3, 4, 6, 8, 9, 12, 13);
                case "indirect", "indirect_gi" -> Set.of(0, 1, 2, 3, 4, 5, 6, 8, 9, 12, 13);
                case "indirect_rr", "indirect_open", "indirect_open_dense", "indirect_cells", "indirect_beams" -> Set.of(0, 1, 2, 3, 4, 6, 8, 9, 12, 13);
                case "indirect_native" -> Set.of(0, 1, 2, 3, 4, 6, 9, 12, 13);
                case "nrd_prepare" -> Set.of(0, 1, 2, 3, 4, 5, 8);
                case "nrd_finish" -> Set.of(1, 2, 5, 6);
                case "local" -> Set.of(0, 1, 2, 3, 4);
                case "reflection_light", "reflection_cells", "reflection_gather" -> Set.of(0, 1, 2, 3, 8);
                case "shadow_bounds" -> Set.of();
                case "shadow_mark" -> Set.of(1, 6, 13);
                case "shadow_visibility" -> Set.of(1, 2, 3);
                case "reflection_order", "scatter_cells" -> Set.of(1);
                case "resolve" -> Set.of(1, 4, 5, 6, 8, 12);
                case "progressive" -> Set.of(1, 4, 5, 6, 8);
                case "water_light", "water_contact" -> Set.of(0, 1, 2, 3, 12);
                case "volumetric", "volume_sites" -> Set.of(0, 1, 2, 3, 9);
                case "volume_light" -> Set.of(0, 1, 2, 3);
                case "water_volume", "water_volume_grid" -> Set.of(0, 1, 2, 3, 4, 9, 12);
                case "water_wake" -> Set.of(12);
                case "wind", "water_step", "water_normals", "water_focus", "water_filter" -> Set.of(1, 12);
                case "sr_prepare" -> Set.of(0, 1, 2, 6, 8);
                case "rr_prepare" -> Set.of(0, 1, 2, 4, 5, 6, 7, 8, 12);
                case "lod_mesh" -> Set.of(1, 2, 4, 5);
                case "sr_finish" -> Set.of(1, 3, 4, 7, 8, 13);
                case "autofocus" -> Set.of(1, 4, 8);
                case "dof_reduce", "dof_blur" -> Set.of(1, 13);
                case "dof_finish" -> Set.of(1, 4, 7, 13);
                case "native_finish" -> Set.of(1, 2, 4, 6, 7, 8, 13);
                case "fg_flip" -> Set.of(0, 1);
                case "precipitation" -> Set.of(1, 4, 6, 8, 13);
                case "offline_resolve" -> Set.of(1, 5, 6, 8);
                case "glare_source" -> Set.of(1, 4, 6, 8, 13);
                case "glare" -> Set.of(1, 4, 13);
                case "exposure" -> Set.of(1, 4, 6, 8, 12);
                case "upscale" -> Set.of(1, 4, 6, 7, 8, 13);
                case "stage_debug" -> Set.of(1, 4, 6, 7, 8, 9, 12);
                default -> throw new AssertionError("Missing shader layout check for " + name);
            };
            check(bindings.equals(expected), name + " descriptor bindings " + bindings);
            if(name.startsWith("dof_") || name.equals("autofocus") || name.equals("upscale") || name.endsWith("_finish"))
                check(offsets.contains(Frame.LENS),name+" lens offset");
            if (Set.of("trace", "trace_native", "trace_orbit", "trace_rr", "trace_layers", "trace_sheltered", "trace_mirror", "air_primary", "air_primary_native", "shore", "shore_rr", "shore_native", "shore_dense", "torch", "volumetric", "volume_sites", "volume_light", "water_volume", "water_volume_grid").contains(name))
                check(offsets.containsAll(Set.of(Volumetrics.AIR, Volumetrics.LIGHT, Volumetrics.GRID)), name + " volume offsets");
            if(name.equals("precipitation")) check(offsets.contains(Frame.WEATHER_OFFSET) &&
                    offsets.contains(Weather.COLUMNS) && offsets.contains(Frame.SPLASHES),"Precipitation offsets "+offsets);
            if(name.equals("trace") || name.equals("trace_native") || name.equals("trace_orbit") || name.equals("trace_rr") ||
                    name.equals("trace_layers") || name.equals("trace_sheltered") || name.equals("trace_mirror")) {
                check(offsets.contains(PuddleMap.META) && offsets.contains(PuddleMap.META+4),"Puddle metadata offsets");
                check(offsets.contains(Frame.HIGH_CLOUD) && offsets.contains(Frame.HIGH_CLOUD+16) &&
                        offsets.contains(Frame.ORBIT) && offsets.contains(Frame.ORBIT+16),name+" orbit and cloud offsets");
            }
            if (bindings.contains(12)) check(offsets.containsAll(Set.of(WaterPass.COLUMNS, WaterPass.MASKS,
                    WaterPass.IMPULSES, WaterPass.HULLS, WaterPass.INPUT_BYTES, WaterPass.STATE_OFFSET, WaterPass.SURFACE_OFFSET, WaterPass.BEAM_OFFSET,
                    WaterPass.PHOTON_OFFSET, WaterPass.FOCUS_OFFSET, WaterPass.WAKE_OFFSET,
                    WaterPass.WAKE_OFFSET+WakeAtlas.TOPS, WaterPass.WAKE_OFFSET+WakeAtlas.KICKS,
                    WaterPass.WAKE_OFFSET+WakeAtlas.STATE, WaterPass.WAKE_OFFSET+WakeAtlas.TILT, WaterPass.PATH_OFFSET)), name + " water field offsets " + offsets);
            if (name.equals("shadow_bounds") || ray)
                check(stride, name + " vertex stride");
            if (ray || name.equals("shadow_mark") || name.equals("reflection_order"))
                check(offsets.contains(Frame.AO) && offsets.contains(Frame.VIEW_BYTES) && offsets.contains(Frame.HEADER)
                    && offsets.contains(Frame.MATERIALS) && offsets.contains(Frame.LIGHT_GRID)
                    && offsets.contains(Frame.DISTANT) && offsets.contains(Frame.SHADOWS), "Vertex or scene ABI " + offsets);
        }
    }
}
