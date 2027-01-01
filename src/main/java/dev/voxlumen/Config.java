package dev.voxlumen;

import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Immutable settings. Save on the client thread, then adopt the snapshot at a frame boundary. */
public record Config(Upscaler.Backend upscaler, Reconstruction reconstruction,
                     DlssPreset dlssPreset, DlssPreset rrPreset, FsrVersion fsrVersion,
                     FrameGen.Backend frameGen, int frameGenMultiplier, Reflex.Mode reflex,
                     int denoise, int samples, int bounces, int specularBounces,
                     int sectionsPerFrame, int memoryMiB, int dynamicQuads, boolean diagnostics, boolean stageDebug, boolean leafCulling,
                     boolean stainedGlassTexture, boolean handLighting, boolean firstPersonPlayer,
                     int shadowBlurStrength, int celestialTilt,
                     boolean rainPuddles, int puddleDistance, boolean volumetricFire, boolean enhancedLava, MaterialMode materialMode,
                     int parallaxMode, int parallaxDepth,
                     Volumes volumes, Water water, Clouds clouds, Effects effects, Lens lens, Grading grading) {
    public record Lens(boolean depthOfField, boolean autoFocus, int focusDistance, int dofStrength,
                       boolean catEye, int catEyeStrength) {}
    public record Effects(boolean adaptiveRendering, boolean restirGI, boolean precipitation, boolean lightning,
                          int cloudResolution, int endSkyDetail, int endDragonDarkening,
                          boolean atmosphere, int fogMode, int fogDensity, int fogCoverage, int fogHeight,
                          int fogThickness, int fogSize, int fogSpeed, int skySaturation, int sunHalo,
                          int nightBrightness, int fillLightStrength, boolean rtao, int aoStrength, int aoRadius,
                          int glassTintStrength, int subsurfaceScattering,
                          int oreGlow, int particleGlow, int portalGlow, boolean progressive, int offlineSamples,
                          int lensFlare, int bloomStrength) {}
    public enum MaterialMode {
        INTEGRATED, LAB_PBR;

        static MaterialMode legacy(String value) {
            return switch (value.strip().toLowerCase(Locale.ROOT)) {
                case "true" -> LAB_PBR;
                case "false" -> INTEGRATED;
                default -> throw new IllegalArgumentException("Invalid labPbr");
            };
        }

        static MaterialMode read(Properties p) {
            try {
                if (!p.containsKey("materialMode") && p.containsKey("labPbr"))
                    return legacy(p.getProperty("labPbr"));
                return valueOf(value(p,"materialMode").strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) { return INTEGRATED; }
        }
    }
    public boolean labPbr() { return materialMode == MaterialMode.LAB_PBR; }

    public enum ToneMap {
        ACES, AGX, REINHARD, LINEAR, NATURAL;
        static ToneMap parse(String name) {
            try { return valueOf(name.strip().toUpperCase(Locale.ROOT)); }
            catch (IllegalArgumentException ex) { return ACES; }
        }
    }
    // Ordinals are shared with exposure.comp.
    public enum AutoExposure {
        OFF, HISTOGRAM, LOG_AVERAGE, CENTER_WEIGHTED, SPOT, HIGHLIGHT_PRIORITY;
        static AutoExposure parse(String name) {
            String mode=name.strip().toUpperCase(Locale.ROOT);
            if(mode.equals("TRUE")) return HISTOGRAM;
            try { return valueOf(mode); }
            catch(IllegalArgumentException ex) { return OFF; }
        }
    }
    public record Grading(ToneMap toneMap,AutoExposure autoExposure,int exposureTenths,int contrast,int saturation,
                          int shadows,int highlights,int temperature,int tint,int hue,int vibrance,
                          int redGain,int greenGain,int blueGain) {
        public Grading(ToneMap toneMap,int exposureTenths,int contrast,int saturation,
                       int shadows,int highlights,int temperature,int tint,int hue,int vibrance,
                       int redGain,int greenGain,int blueGain) {
            this(toneMap,AutoExposure.OFF,exposureTenths,contrast,saturation,shadows,highlights,
                    temperature,tint,hue,vibrance,redGain,greenGain,blueGain);
        }
        public Grading(ToneMap toneMap,int exposureTenths,int contrast,int saturation) {
            this(toneMap,exposureTenths,contrast,saturation,0,0,0,0,0,0,100,100,100);
        }
    }
    public record Volumes(boolean enabled,int quality,int distance,int density,int anisotropy,
                          int sun,int moon,int local,int lightning,int cloudShadows,int water) {}
    public record Water(boolean enabled, int strength, int scale, int speed, int detail, int interactionStrength,
                        int causticStrength, int causticDispersion, boolean vanilla) {
        public Water(boolean enabled,int strength,int scale,int speed,int detail,int interactionStrength,
                     int causticStrength,int causticDispersion) {
            this(enabled,strength,scale,speed,detail,interactionStrength,causticStrength,causticDispersion,false);
        }
        public Water(boolean enabled,int strength,int scale,int speed,int detail,int interactionStrength) {
            this(enabled,strength,scale,speed,detail,interactionStrength,85,100);
        }
    }
    public record Clouds(boolean enabled, int quality, int coverage, int density, int noiseDensity,
                         int height, int thickness, int speed, int detail, int shadows, int type,
                         boolean high, int highType, int highCoverage, int highDensity, int highGap, int highSpeed,
                         boolean cartoon) {
        int upperBase() { return height + thickness + highGap; }
        int upperDepth() { return highType == 0 ? 240 : 380; }
        boolean upperVisible() { return !cartoon && enabled && high && highCoverage > 0 && highDensity > 0 && coverage > 0 && density > 0; }
        // Keep a similar angular footprint at the two preset heights. A zero noise setting gives the largest tiles.
        double tileSize() { return height * (.365 - .0008 * noiseDensity); }
        int layerDepth() {
            if (!cartoon) return thickness;
            return (int)Math.round(tileSize() * (.26 + .12 * Math.min(1., (double)thickness / height)));
        }
        int ceiling() { return high && !cartoon ? upperBase() + upperDepth() : height + layerDepth(); }
    }
    public static final Logger LOG = LoggerFactory.getLogger("VoxLumen");
    private static volatile Config active;
    static Path path() { return FabricLoader.getInstance().getConfigDir().resolve("voxlumen.properties"); }
    public static Config current() {
        Config c = active;
        if (c != null) return c;
        synchronized (Config.class) {
            if (active != null) return active;
            var p = new Properties();
            try {
                var target = path();
                if (Files.isRegularFile(target)) {
                    try (var r = Files.newBufferedReader(target)) { p.load(r); }
                } else defaults().write(target);
            } catch (IOException | IllegalArgumentException ex) {
                LOG.warn("Could not load VoxLumen settings", ex);
            }
            return active = parse(p);
        }
    }
    // A live-preview provider may override current() without changing the saved configuration.
    static boolean isApplied(Config value) { return value != null && value.equals(active); }
    public static Config defaults() { return parse(new Properties()); }
    public static synchronized void apply(Config value) throws IOException {
        Config previous = active;
        value.write(path());
        active = value;
        LibraryPrompts.onExternalApply(previous, value);
    }
    // The JAR, a new installation, missing fields and both menus share one preset.
    private static final Properties BUNDLED = loadDefaults();
    private static Properties loadDefaults() {
        var settings = new Properties();
        try (var in = Config.class.getResourceAsStream("/voxlumen/default.properties")) {
            settings.load(Objects.requireNonNull(in, "Missing VoxLumen preset"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return settings;
    }
    public static Config parse(Properties p) {
        // A fresh profile never requires a vendor runtime. Retain old preset-only
        // files, the legacy checkbox and explicitly selected reconstruction methods.
        String algorithm = p.getProperty("upscaler");
        String preset = p.getProperty("reconstruction");
        var mode = Reconstruction.parse(preset != null ? preset : value(p, "reconstruction"));
        if (preset == null && (Upscaler.Backend.parse(algorithm, mode) != Upscaler.Backend.NATIVE ||
                (algorithm == null && Boolean.parseBoolean(p.getProperty("dlssUltraPerformance", "").strip()))))
            mode = Reconstruction.QUALITY;
        var upscaler = Upscaler.Backend.parse(algorithm, mode);
        var dlss = choice(p, "dlssPreset", DlssPreset.AUTO);
        var rr = choice(p, "rrPreset", DlssPreset.AUTO);
        var fsr = choice(p, "fsrVersion", FsrVersion.AUTO);
        if (!dlss.supports(Upscaler.Backend.DLSS)) dlss = DlssPreset.AUTO;
        if (!rr.supports(Upscaler.Backend.DLSS_RR)) rr = DlssPreset.AUTO;
        var fg = FrameGen.Backend.parse(value(p,"frameGen"));
        int fgMult = number(p,"frameGenMultiplier",2,4);
        var reflex = Reflex.Mode.parse(value(p,"reflex"));
        int spp = number(p,"samples",1,4);
        int shadowBlur = number(p,"shadowBlurStrength",0,200);
        if (p.getProperty("shadowBlurStrength") == null) {
            if (p.getProperty("sunShadowSmoothing") != null || p.getProperty("shadowWidth") != null) {
                int oldSmoothing = number(p,"sunShadowSmoothing",100,0,100);
                int oldWidth = number(p,"shadowWidth",4,0,100);
                shadowBlur = oldSmoothing == 0 ? 0 : Math.min(200,
                        oldSmoothing + Math.max(0, (oldWidth - 4) * 100 / 96));
            } else if (p.getProperty("shadowBlur") != null || p.getProperty("pcfShadows") != null) {
                int oldWidth = number(p,"shadowBlur",2,0,3);
                boolean oldPcf = oldWidth != 0 && Boolean.parseBoolean(p.getProperty("pcfShadows","true").strip());
                shadowBlur = oldPcf ? 100 : 0;
            }
        }
        return new Config(upscaler,mode,dlss,rr,fsr,fg,fgMult,reflex,number(p,"denoise",0,4),spp==3?2:spp,
            number(p,"bounces",1,5),number(p,"specularBounces",1,8),number(p,"sectionsPerFrame",1,32),
            number(p,"terrainMiB",128,4096),
            number(p,"dynamicQuads",1024,131072), enabled(p,"diagnostics"), enabled(p,"stageDebug"),
            enabled(p,"leafCulling"),
            enabled(p,"stainedGlassTexture"),
            enabled(p,"handLighting"),
            enabled(p,"firstPersonPlayer"),
            shadowBlur,number(p,"celestialTilt",-80,80),
            enabled(p,"rainPuddles"),
            number(p,"puddleDistance",1,32),
            enabled(p,"volumetricFire"),
            enabled(p,"enhancedLava"),
            MaterialMode.read(p),
            number(p,"parallaxMode",0,1),number(p,"parallaxDepth",0,50),
            new Volumes(enabled(p,"volumetricLighting"),
                    number(p,"volumeQuality",0,2),number(p,"volumeDistance",8,192),
                    number(p,"volumeDensity",0,300),number(p,"volumeAnisotropy",0,90),
                    number(p,"volumeSun",0,300),number(p,"volumeMoon",0,300),
                    number(p,"volumeLocal",0,300),number(p,"volumeLightning",0,300),
                    number(p,"volumeCloudShadows",0,100),number(p,"volumeWater",0,300)),
            new Water(enabled(p,"waterWaves"),
                    number(p,"waveStrength",0,200),number(p,"waveScale",25,400),
                    number(p,"waveSpeed",0,300),number(p,"waveDetail",0,2),
                    number(p,"interactionStrength",0,300),number(p,"causticStrength",0,100),
                    number(p,"causticDispersion",0,200),enabled(p,"vanillaWater")),
            new Clouds(enabled(p,"volumetricClouds"),
                    number(p,"cloudQuality",0,2),number(p,"cloudCoverage",0,100),
                    number(p,"cloudDensity",0,300),number(p,"cloudNoiseDensity",0,100),
                    number(p,"cloudHeight",96,3000),number(p,"cloudThickness",40,2000),
                    number(p,"cloudSpeed",0,400),number(p,"cloudDetail",1,6),
                    number(p,"cloudShadows",0,100),number(p,"cloudType",0,2),
                    enabled(p,"highClouds"),number(p,"highCloudType",0,1),
                    number(p,"highCloudCoverage",0,100),number(p,"highCloudDensity",0,200),
                    number(p,"highCloudGap",240,3600),number(p,"highCloudSpeed",0,400),enabled(p,"cartoonClouds")),
            new Effects(enabled(p,"adaptiveRendering"),enabled(p,"restirGI"),enabled(p,"precipitation"),
                        enabled(p,"lightning"),number(p,"cloudResolution",50,150),
                        number(p,"endSkyDetail",0,200),number(p,"endDragonDarkening",0,80),
                        enabled(p,"atmosphere"),number(p,"fogMode",0,2),number(p,"fogDensity",0,200),
                        number(p,"fogCoverage",0,100),number(p,"fogHeight",-64,320),
                        number(p,"fogThickness",4,160),number(p,"fogSize",16,256),number(p,"fogSpeed",0,400),
                        number(p,"skySaturation",0,200),number(p,"sunHalo",0,200),
                        number(p,"nightBrightness",0,200),number(p,"fillLightStrength",0,200),
                        enabled(p,"rtao"),number(p,"aoStrength",0,100),number(p,"aoRadius",25,250),
                        number(p,"glassTintStrength",0,200),number(p,"subsurfaceScattering",0,200),
                        number(p,"oreGlow",0,300),
                        number(p,"particleGlow",0,300),number(p,"portalGlow",0,300),
                        enabled(p,"progressive"),number(p,"offlineSamples",64,4096),number(p,"lensFlare",0,200),
                        number(p,"bloomStrength",0,200)),
            new Lens(enabled(p,"depthOfField"),enabled(p,"autoFocus"),number(p,"focusDistance",1,128),
                     number(p,"dofStrength",0,200),enabled(p,"catEye"),number(p,"catEyeStrength",0,100)),
            new Grading(ToneMap.parse(value(p,"toneMap")),
                    AutoExposure.parse(value(p,"autoExposure")),
                    number(p,"exposureTenths",-40,40),
                    number(p,"contrast",50,150),number(p,"saturation",0,200),
                    number(p,"shadows",-100,100),number(p,"highlights",-100,100),
                    number(p,"temperature",-100,100),number(p,"tint",-100,100),
                    number(p,"hue",-180,180),number(p,"vibrance",-100,100),
                    number(p,"redGain",0,200),number(p,"greenGain",0,200),number(p,"blueGain",0,200)));
    }
    private static <E extends Enum<E>> E choice(Properties p, String key, E fallback) {
        try {
            return Enum.valueOf(fallback.getDeclaringClass(), value(p, key).strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            return fallback;
        }
    }

    private static String value(Properties p, String key) {
        return p.getProperty(key, BUNDLED.getProperty(key));
    }
    private static boolean enabled(Properties p, String key) {
        return Boolean.parseBoolean(value(p,key).strip());
    }
    private static int number(Properties p, String key, int lo, int hi) {
        return number(p, key, Integer.parseInt(BUNDLED.getProperty(key)), lo, hi);
    }
    private static int number(Properties p, String key, int def, int lo, int hi) {
        String raw = p.getProperty(key);
        if (raw == null) return def;
        try { return Math.clamp(Integer.parseInt(raw.strip()), lo, hi); }
        catch (NumberFormatException ex) { return def; }
    }
    private String serialized() {
        return String.format(Locale.ROOT, """
                    # VoxLumen. Editable under Video Settings. Minecraft draws the HUD.
                    # NATIVE, DLSS, DLSS_RR, FSR
                    upscaler=%s
                    # NATIVE, DLAA, QUALITY, BALANCED, PERFORMANCE, ULTRA_PERFORMANCE
                    reconstruction=%s
                    dlssPreset=%s
                    rrPreset=%s
                    fsrVersion=%s
                    # OFF, DLSS_FG, FSR_FG. Multiplier 2, 3 or 4 (3x/4x require RTX 50 DLSS-FG).
                    frameGen=%s
                    frameGenMultiplier=%d
                    # OFF, ON, ON_BOOST (NVIDIA Reflex via VK_NV_low_latency2).
                    reflex=%s
                    # 0 off, 1 standard, 2 strong, 3 NRD REBLUR, 4 NRD RELAX. Samples per pixel 1, 2 or 4.
                    denoise=%d
                    samples=%d
                    bounces=%d
                    specularBounces=%d
                    sectionsPerFrame=%d
                    terrainMiB=%d
                    dynamicQuads=%d
                    diagnostics=%s
                    stageDebug=%s
                    leafCulling=%s
                    stainedGlassTexture=%s
                    handLighting=%s
                    firstPersonPlayer=%s
                    # Sun and moon shadow blur strength in percent. Values above 100 widen PCF filtering.
                    shadowBlurStrength=%d
                    celestialTilt=%d
                    rainPuddles=%s
                    puddleDistance=%d
                    volumetricFire=%s
                    enhancedLava=%s
                    # INTEGRATED, LAB_PBR
                    materialMode=%s
                    # 0 sharp, 1 smooth. Maximum relief depth as a percentage of the sprite width.
                    parallaxMode=%d
                    parallaxDepth=%d
                    volumetricLighting=%s
                    volumeQuality=%d
                    volumeDistance=%d
                    volumeDensity=%d
                    volumeAnisotropy=%d
                    volumeSun=%d
                    volumeMoon=%d
                    volumeLocal=%d
                    volumeLightning=%d
                    volumeCloudShadows=%d
                    volumeWater=%d
                    waterWaves=%s
                    vanillaWater=%s
                    waveStrength=%d
                    interactionStrength=%d
                    waveScale=%d
                    waveSpeed=%d
                    waveDetail=%d
                    causticStrength=%d
                    causticDispersion=%d
                    volumetricClouds=%s
                    cartoonClouds=%s
                    cloudQuality=%d
                    cloudCoverage=%d
                    cloudDensity=%d
                    cloudNoiseDensity=%d
                    cloudHeight=%d
                    cloudThickness=%d
                    cloudSpeed=%d
                    cloudDetail=%d
                    cloudShadows=%d
                    cloudType=%d
                    highClouds=%s
                    highCloudType=%d
                    highCloudCoverage=%d
                    highCloudDensity=%d
                    highCloudGap=%d
                    highCloudSpeed=%d
                    adaptiveRendering=%s
                    restirGI=%s
                    precipitation=%s
                    lightning=%s
                    cloudResolution=%d
                    endSkyDetail=%d
                    endDragonDarkening=%d
                    atmosphere=%s
                    fogMode=%d
                    fogDensity=%d
                    fogCoverage=%d
                    fogHeight=%d
                    fogThickness=%d
                    fogSize=%d
                    fogSpeed=%d
                    skySaturation=%d
                    sunHalo=%d
                    nightBrightness=%d
                    fillLightStrength=%d
                    # Ray-traced ambient occlusion strength in percent and radius in cm (100 per block).
                    rtao=%s
                    aoStrength=%d
                    aoRadius=%d
                    glassTintStrength=%d
                    subsurfaceScattering=%d
                    oreGlow=%d
                    particleGlow=%d
                    portalGlow=%d
                    progressive=%s
                    offlineSamples=%d
                    lensFlare=%d
                    bloomStrength=%d
                    # Focus distance in blocks, blur and cat-eye strengths in percent.
                    depthOfField=%s
                    autoFocus=%s
                    focusDistance=%d
                    dofStrength=%d
                    catEye=%s
                    catEyeStrength=%d
                    # ACES, AGX, REINHARD, LINEAR, NATURAL.
                    toneMap=%s
                    # OFF, HISTOGRAM, LOG_AVERAGE, CENTER_WEIGHTED, SPOT, HIGHLIGHT_PRIORITY
                    autoExposure=%s
                    # Exposure compensation in tenths of a stop applies in every mode.
                    exposureTenths=%d
                    contrast=%d
                    saturation=%d
                    # Signed adjustments from -100 to 100. Hue in degrees. RGB gains in percent.
                    shadows=%d
                    highlights=%d
                    temperature=%d
                    tint=%d
                    hue=%d
                    vibrance=%d
                    redGain=%d
                    greenGain=%d
                    blueGain=%d
                    """, upscaler,reconstruction,dlssPreset,rrPreset,fsrVersion,frameGen,frameGenMultiplier,reflex,
                            denoise,samples,bounces,specularBounces,sectionsPerFrame,memoryMiB,dynamicQuads,
                            diagnostics,stageDebug,leafCulling,stainedGlassTexture,handLighting,firstPersonPlayer,shadowBlurStrength,celestialTilt,
                            rainPuddles,puddleDistance,volumetricFire,enhancedLava,materialMode,parallaxMode,parallaxDepth,
                            volumes.enabled,volumes.quality,volumes.distance,volumes.density,volumes.anisotropy,
                            volumes.sun,volumes.moon,volumes.local,volumes.lightning,volumes.cloudShadows,volumes.water,
                            water.enabled,water.vanilla,water.strength,water.interactionStrength,water.scale,water.speed,water.detail,
                            water.causticStrength,water.causticDispersion,
                            clouds.enabled,clouds.cartoon,clouds.quality,clouds.coverage,clouds.density,clouds.noiseDensity,
                            clouds.height,clouds.thickness,clouds.speed,clouds.detail,clouds.shadows,
                            clouds.type,clouds.high,clouds.highType,clouds.highCoverage,clouds.highDensity,clouds.highGap,clouds.highSpeed,
                            effects.adaptiveRendering,effects.restirGI,effects.precipitation,effects.lightning,
                            effects.cloudResolution,effects.endSkyDetail,effects.endDragonDarkening,
                            effects.atmosphere,effects.fogMode,effects.fogDensity,effects.fogCoverage,
                            effects.fogHeight,effects.fogThickness,effects.fogSize,effects.fogSpeed,effects.skySaturation,
                            effects.sunHalo,effects.nightBrightness,effects.fillLightStrength,
                            effects.rtao,effects.aoStrength,effects.aoRadius,
                            effects.glassTintStrength,effects.subsurfaceScattering,effects.oreGlow,effects.particleGlow,
                            effects.portalGlow,effects.progressive,effects.offlineSamples,effects.lensFlare,effects.bloomStrength,
                            lens.depthOfField,lens.autoFocus,lens.focusDistance,lens.dofStrength,lens.catEye,lens.catEyeStrength,
                            grading.toneMap,grading.autoExposure,grading.exposureTenths,grading.contrast,grading.saturation,
                            grading.shadows,grading.highlights,grading.temperature,grading.tint,grading.hue,
                            grading.vibrance,grading.redGain,grading.greenGain,grading.blueGain);
    }
    Properties properties() {
        var p = new Properties();
        try { p.load(new StringReader(serialized())); }
        catch (IOException impossible) { throw new AssertionError(impossible); }
        return p;
    }
    void write(Path file) throws IOException {
        writeFile(file, serialized(), true);
    }
    static void writeFile(Path file, String contents, boolean replace) throws IOException {
        Files.createDirectories(file.getParent());
        var temp = Files.createTempFile(file.getParent(), "voxlumen-", ".tmp");
        try {
            Files.writeString(temp, contents, StandardCharsets.UTF_8);
            // ATOMIC_MOVE may replace existing files even without REPLACE_EXISTING.
            if (!replace) Files.move(temp, file);
            else try { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
