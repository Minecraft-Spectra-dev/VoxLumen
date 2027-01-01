package dev.voxlumen;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Verify a VoxLumen release jar without launching Fabric or touching a GPU. */
public final class ArchiveVerifier {
    private static final byte[] PNG_IHDR = HexFormat.of().parseHex("89504e470d0a1a0a0000000d49484452");
    private static final byte[] SPIRV_MAGIC = HexFormat.of().parseHex("03022307");
    private static final List<String> SHADERS = List.of(
            "coverage", "refresh", "atmosphere", "clouds", "fog", "volumetric", "trace", "trace_native", "trace_orbit", "trace_rr", "air_primary", "air_primary_native", "shore", "shore_rr", "shore_native", "shore_dense", "reflection_light", "torch", "lod_mesh", "indirect", "indirect_rr", "indirect_native", "indirect_open", "indirect_open_dense", "indirect_gi", "local", "resolve", "progressive", "offline_resolve", "exposure", "precipitation",
            "shadow_bounds", "shadow_mark", "shadow_visibility", "indirect_cells", "reflection_cells", "reflection_order",
            "trace_layers", "trace_sheltered", "trace_mirror", "mirror_links", "beam_list", "beam_light", "reflection_gather", "indirect_beams",
            "glare_source", "glare", "autofocus", "dof_reduce", "dof_blur", "dof_finish",
            "upscale", "stage_debug", "sr_prepare", "rr_prepare", "sr_finish", "native_finish", "fg_flip", "nrd_prepare", "nrd_finish",
            "volume_sites", "volume_light", "scatter_cells", "wind", "water_contact", "water_step", "water_wake", "water_normals", "water_light", "water_focus", "water_filter", "water_volume", "water_volume_grid");

    private ArchiveVerifier() {}

    private static void require(boolean test, String message) {
        if (!test) throw new IllegalArgumentException(message);
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        if (needle.length == 0 || needle.length > haystack.length) return false;
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static String findOnPath(String command) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) return null;
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        List<String> names = windows && !command.endsWith(".exe") ? List.of(command + ".exe", command) : List.of(command);
        for (String dir : pathEnv.split(PatternQuote(File.pathSeparator))) {
            if (dir.isBlank()) continue;
            for (String name : names) {
                Path candidate = Path.of(dir, name);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate.toString();
                }
            }
        }
        return null;
    }

    private static String PatternQuote(String s) {
        return java.util.regex.Pattern.quote(s);
    }

    private static boolean isAllowedEntry(String n) {
        return n.startsWith("dev/voxlumen/") || n.startsWith("dev/") || n.startsWith("META-INF/")
                || n.startsWith("voxlumen/") || n.startsWith("assets/voxlumen/") || n.startsWith("assets/")
                || n.equals("fabric.mod.json") || n.equals("voxlumen.mixins.json")
                || n.equals("voxlumen.hyperion.mixins.json") || n.equals("voxlumen.sodium.mixins.json");
    }

    private static boolean isForbiddenEntry(String n) {
        return n.startsWith("com/mojang/") || n.startsWith("net/minecraft/") || n.startsWith("org/lwjgl/")
                || n.startsWith("META-INF/services/")
                || n.contains("/Mock") || n.contains("/TransformService")
                || n.endsWith("/Checks.class") || n.endsWith("/ArtifactChecks.class")
                || n.endsWith("/Spirv.class") || n.endsWith("/ModArtifact.class")
                || n.endsWith("/ArchiveVerifier.class");
    }

    private static boolean nonEmptyString(JsonObject obj, String key) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() && !obj.get(key).getAsString().isEmpty();
    }

    public static void main(String[] args) throws Exception {
        Path jar = null;
        String sourceVersion = null;
        String minecraft = "26.4";
        String validator = null;
        boolean requireDlss = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--source-version" -> sourceVersion = args[++i];
                case "--minecraft" -> minecraft = args[++i];
                case "--validator" -> validator = args[++i];
                case "--require-dlss" -> requireDlss = true;
                default -> {
                    if (args[i].startsWith("--") || jar != null) {
                        throw new IllegalArgumentException("Unexpected argument: " + args[i]);
                    }
                    jar = Path.of(args[i]);
                }
            }
        }
        require(jar != null && Files.isRegularFile(jar), "Missing jar file: " + jar);
        require(sourceVersion != null && !sourceVersion.isBlank(), "Missing --source-version");
        if (validator == null || validator.isBlank()) {
            validator = findOnPath("spirv-val");
        }

        Path tmp = Files.createTempDirectory("voxlumen-verify-");
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            Map<String, byte[]> entries = new LinkedHashMap<>();
            List<String> allNames = new ArrayList<>();
            Enumeration<? extends ZipEntry> it = zip.entries();
            while (it.hasMoreElements()) {
                ZipEntry entry = it.nextElement();
                String name = entry.getName();
                allNames.add(name);
                if (!entry.isDirectory()) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        entries.put(name, in.readAllBytes());
                    }
                }
            }
            Set<String> names = new HashSet<>(allNames);
            require(allNames.size() == names.size(), "Duplicate archive entry");
            for (String name : allNames) {
                require(isAllowedEntry(name), "Extraneous package: " + name);
                require(!isForbiddenEntry(name), "Game or tests packaged: " + name);
            }

            byte[] modRaw = entries.get("fabric.mod.json");
            require(modRaw != null, "Missing fabric.mod.json");
            JsonObject mod = JsonParser.parseString(new String(modRaw, StandardCharsets.UTF_8)).getAsJsonObject();
            String modId = mod.get("id").getAsString();
            String modVersion = mod.get("version").getAsString();
            String mcDepends = mod.getAsJsonObject("depends").get("minecraft").getAsString();
            ModArtifact.checkIdentity(jar.getFileName().toString(), modId, modVersion, mcDepends, sourceVersion, minecraft);
            for (String relation : List.of("depends", "breaks", "conflicts")) {
                require(!mod.has(relation) || !mod.getAsJsonObject(relation).has("sodium"),
                        "Sodium must not block game startup");
            }

            JsonArray authors = mod.getAsJsonArray("authors");
            require(authors != null && authors.size() == 1 && "Spectra".equals(authors.get(0).getAsString()),
                    "Wrong mod author");
            System.out.println("Checked " + mod.get("name").getAsString() + " " + modVersion + " by " + authors.get(0).getAsString());

            require(mod.has("icon") && "assets/voxlumen/icon.png".equals(mod.get("icon").getAsString()),
                    "Missing mod icon metadata");
            byte[] icon = entries.get("assets/voxlumen/icon.png");
            require(icon != null && icon.length >= 24
                    && Arrays.equals(icon, 0, PNG_IHDR.length, PNG_IHDR, 0, PNG_IHDR.length), "Invalid mod icon");
            int iconW = ByteBuffer.wrap(icon, 16, 4).order(ByteOrder.BIG_ENDIAN).getInt();
            int iconH = ByteBuffer.wrap(icon, 20, 4).order(ByteOrder.BIG_ENDIAN).getInt();
            require(iconW == iconH && iconW >= 64, "Invalid mod icon dimensions");
            System.out.println("Fabric icon " + iconW + " px, SHA-256 " + sha256(icon));

            byte[] splash = entries.get("assets/voxlumen/textures/gui/loading.png");
            require(splash != null && splash.length >= 24
                    && Arrays.equals(splash, 0, PNG_IHDR.length, PNG_IHDR, 0, PNG_IHDR.length)
                    && ByteBuffer.wrap(splash).getInt(16) == 2048 && ByteBuffer.wrap(splash).getInt(20) == 512,
                    "Invalid startup texture atlas");

            for (String legacy : List.of("dev/voxlumen/Hud.class", "voxlumen/hud.spv")) {
                require(!names.contains(legacy), "Legacy HUD included");
            }
            require(names.contains("dev/voxlumen/SettingsScreen.class"), "Missing settings screen");

            for (String name : List.of("LoadingSplash", "BuiltinPreset", "PresetFormat", "PresetPicker", "PresetPicker$Dialog", "PresetTransfer", "PresetTransfer$Result",
                    "LibraryDownloadScreen", "LibraryLayout", "QualityDraft", "LibraryPrompts", "RuntimeLibraries",
                    "FrameGen", "FrameGenPacer", "FrameGenSurface", "Reflex", "Ngx", "Ffx", "Nrd",
                    "DirectReservoirs", "IndirectReservoirs", "StageDebug", "OfflineRender", "OfflineTextures", "OfflineWorld", "OfflineProgress",
                    "SodiumMenu", "SodiumTerrain", "SodiumQuads", "TerrainSection")) {
                require(names.contains("dev/voxlumen/" + name + ".class"), "Missing component " + name);
            }
            byte[] defaultsRaw = entries.get("voxlumen/default.properties");
            require(defaultsRaw != null, "Missing default.properties");
            for (String tier : List.of("High", "Low")) {
                byte[] raw = entries.get("voxlumen/presets/VoxLumen-preset-" + tier + ".properties");
                require(raw != null && new String(raw, StandardCharsets.UTF_8).lines()
                        .anyMatch("voxlumen.presetVersion=1"::equals), "Missing built-in preset " + tier);
            }
            List<String> defaults = Arrays.asList(new String(defaultsRaw, StandardCharsets.UTF_8).split("\\R"));
            Set<String> defaultSet = new HashSet<>(defaults);
            require(defaultSet.contains("leafCulling=false"), "Leaf culling must default to off");
            require(defaultSet.contains("shadowBlurStrength=100")
                    && !defaultSet.contains("shadowWidth=4") && !defaultSet.contains("sunShadowSmoothing=100"),
                    "Unexpected legacy shadow defaults");
            require(defaultSet.contains("restirGI=false"), "Spatial ReSTIR GI must be opt-in");
            require(defaultSet.containsAll(Set.of("rtao=true","aoStrength=70","aoRadius=100")), "Missing RTAO defaults");
            require(defaultSet.containsAll(Set.of("depthOfField=false", "autoFocus=true", "focusDistance=6",
                    "dofStrength=100", "catEye=false", "catEyeStrength=70")), "Missing depth of field defaults");
            require(defaultSet.contains("vanillaWater=false") && defaultSet.contains("waveStrength=107") && defaultSet.contains("interactionStrength=209")
                    && defaultSet.contains("waveScale=130") && defaultSet.contains("waveDetail=2"),
                    "Missing current water controls");
            require(defaultSet.contains("causticStrength=85") && defaultSet.contains("causticDispersion=100"),
                    "Missing caustic and dispersion defaults");
            require(defaultSet.containsAll(Set.of("upscaler=NATIVE","reconstruction=NATIVE","frameGen=OFF",
                    "dlssPreset=AUTO","rrPreset=AUTO","fsrVersion=AUTO",
                    "frameGenMultiplier=2","reflex=OFF",
                    "denoise=2","samples=2","bounces=2","specularBounces=3","diagnostics=false","stageDebug=false",
                    "shadowBlurStrength=100","subsurfaceScattering=100","celestialTilt=9","progressive=false","offlineSamples=1024",
                    "toneMap=REINHARD","autoExposure=CENTER_WEIGHTED","exposureTenths=0",
                    "contrast=103","saturation=94")), "Missing saved render and grading defaults");
            require(defaultSet.contains("rainPuddles=true") && defaultSet.contains("puddleDistance=32"),
                    "Missing rain puddle defaults");
            require(defaultSet.contains("volumetricFire=false") && defaultSet.contains("enhancedLava=false"),
                    "Missing saved fire and lava defaults");
            require(names.contains("dev/voxlumen/Config$MaterialMode.class")
                    && defaultSet.containsAll(Set.of("materialMode=INTEGRATED","parallaxMode=0","parallaxDepth=30")),
                    "Missing material mode or relief defaults");
            require(defaultSet.containsAll(Set.of("volumetricLighting=true","volumeQuality=0","volumeDistance=64",
                    "volumeDensity=100","volumeAnisotropy=55","volumeSun=100","volumeMoon=156","volumeLocal=145",
                    "volumeLightning=100","volumeCloudShadows=100","volumeWater=100")), "Missing saved volumetric defaults");

            var descriptor = entries.get("assets/voxlumen/hyperion/settings.json");
            require(descriptor != null, "Missing optional Hyperion menu descriptor");
            var schema = JsonParser.parseString(new String(descriptor, StandardCharsets.UTF_8)).getAsJsonObject();
            var schemaKeys = new HashSet<String>();
            var properties = new HashSet<String>();
            var pages = List.of("upscaling", "performance", "shadows", "volumes", "materials",
                    "waves", "sky", "fogBanks", "cloudLayers", "upperClouds", "exposure", "color");
            var menus = schema.getAsJsonArray("menus");
            require(schema.get("version").getAsInt() == 1 && menus.size() == pages.size(),
                    "Unsupported Hyperion settings layout");
            for (int i = 0; i < menus.size(); i++) {
                var item = menus.get(i).getAsJsonObject();
                String id = pages.get(i);
                require(id.equals(item.get("id").getAsString())
                        && ("voxlumen.page." + id).equals(item.get("label").getAsString()),
                        "Unexpected Hyperion category at " + i);
                schemaKeys.add(item.get("label").getAsString());
                for (var group : item.getAsJsonArray("groups")) {
                    var section = group.getAsJsonObject();
                    String heading = section.get("label").getAsString();
                    if (!heading.isBlank()) schemaKeys.add(heading);
                    for (var value : section.getAsJsonArray("options")) {
                        var opt = value.getAsJsonObject();
                        require(Set.of("slider", "choice", "toggle").contains(opt.get("type").getAsString()),
                                "Unsupported Hyperion control");
                        require(properties.add(opt.get("property").getAsString()), "Duplicate Hyperion option");
                        if (opt.get("property").getAsString().equals("denoise")) {
                            var values = opt.getAsJsonArray("values");
                            require("choice".equals(opt.get("type").getAsString()) && values.size() == 5, "Missing NRD choices");
                            for (int mode = 0; mode < values.size(); mode++) {
                                var choice = values.get(mode).getAsJsonObject();
                                require(choice.get("value").getAsInt() == mode &&
                                        ("voxlumen.strength." + mode).equals(choice.get("label").getAsString()),
                                        "Incorrect denoiser choice " + mode);
                            }
                        }
                        schemaKeys.add(opt.get("label").getAsString());
                        require(!opt.has("hint"), "Unexpected setting description");
                        if (opt.has("values")) for (var choice : opt.getAsJsonArray("values")) {
                            if (!choice.isJsonObject()) continue;
                            var o = choice.getAsJsonObject();
                            require(!o.has("hint"), "Unexpected choice description");
                            if (o.has("label")) schemaKeys.add(o.get("label").getAsString());
                        }
                    }
                }
            }
            require(properties.contains("shadowBlurStrength") && !properties.contains("shadowWidth")
                    && !properties.contains("sunShadowSmoothing"), "Unexpected shadow controls in Hyperion menu");
            var expectedProperties = new HashSet<String>();
            for (String line : defaults) {
                if (!line.isBlank() && !line.startsWith("#")) expectedProperties.add(line.split("=", 2)[0]);
            }
            require(properties.size() == 119 && !properties.contains("radius") && properties.equals(expectedProperties),
                    "Incomplete Hyperion options");
            require(defaultSet.containsAll(Set.of("fogMode=1","fogDensity=100","fogCoverage=46","fogHeight=58",
                    "fogThickness=36","fogSize=80","fogSpeed=100")), "Missing fog bank defaults");
            require(defaultSet.containsAll(Set.of("cartoonClouds=false","cloudType=0","highClouds=true","cloudQuality=2","cloudCoverage=40",
                    "cloudDensity=148","cloudNoiseDensity=31","cloudHeight=1808","cloudThickness=1980",
                    "cloudShadows=0","highCloudType=1","highCloudCoverage=24","highCloudDensity=15",
                    "highCloudGap=2380","highCloudSpeed=221")), "Missing saved two-layer cloud defaults");
            require(names.contains("dev/voxlumen/HyperionPanel.class") && names.contains("dev/voxlumen/compat/HyperionPanelMixin.class")
                    && names.contains("dev/voxlumen/compat/HyperionPresetsMixin.class")
                    && names.contains("voxlumen.hyperion.mixins.json"), "Missing optional Hyperion integration");
            require(mod.getAsJsonArray("mixins").asList().stream()
                    .anyMatch(el -> "voxlumen.hyperion.mixins.json".equals(el.getAsString()))
                    && !mod.getAsJsonObject("depends").has("hyperion"), "Hyperion must remain optional");
            var integration = JsonParser.parseString(new String(entries.get("voxlumen.hyperion.mixins.json"),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            require(!integration.get("required").getAsBoolean()
                            && names.contains("dev/voxlumen/compat/HyperionPlugin.class")
                            && "dev.voxlumen.compat.HyperionPlugin".equals(integration.get("plugin").getAsString())
                            && "dev.voxlumen.compat".equals(integration.get("package").getAsString()),
                    "Incorrect optional Hyperion mixin descriptor");
            require(names.stream().noneMatch(n -> n.startsWith("assets/hyperion/") || n.startsWith("dev/hyperion/")),
                    "Hyperion resources and classes belong to the host mod");

            Set<String> keys = null;
            for (String language : List.of("zh_cn", "en_us")) {
                byte[] langRaw = entries.get("assets/voxlumen/lang/" + language + ".json");
                require(langRaw != null, "Missing language " + language);
                JsonObject messages = JsonParser.parseString(new String(langRaw, StandardCharsets.UTF_8)).getAsJsonObject();
                require(nonEmptyString(messages, "voxlumen.sodium.incompatible")
                        && nonEmptyString(messages, "voxlumen.sodium.action"), "Missing Sodium warning in " + language);
                for (String title : schemaKeys) {
                    require(nonEmptyString(messages, title), "Missing Hyperion translation " + title);
                }
                Set<String> currentKeys = messages.keySet();
                require(keys == null || keys.equals(currentKeys), "Different language keys");
                keys = currentKeys;
                for (String page : pages) {
                    require(nonEmptyString(messages, "voxlumen.page." + page), "Missing native category " + page);
                }
                for (String stage : List.of("final", "raw", "filtered", "primary", "ao", "shadow", "response",
                        "normal", "depth", "flags", "contribution", "composite", "rr", "accumulated")) {
                    require(nonEmptyString(messages, "voxlumen.stage." + stage), "Missing debug stage " + stage);
                }
                for (String tone : List.of("aces", "agx", "reinhard", "linear", "natural")) {
                    require(nonEmptyString(messages, "voxlumen.toneMap." + tone), "Missing mapper " + tone);
                }
                require(nonEmptyString(messages, "voxlumen.autoExposure"), "Missing auto exposure control");
                for (String mode : List.of("off", "histogram", "log_average", "center_weighted", "spot", "highlight_priority")) {
                    require(nonEmptyString(messages, "voxlumen.autoExposure." + mode), "Missing metering mode " + mode);
                }
                for (String line : defaults) {
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int eq = line.indexOf('=');
                    String key = eq >= 0 ? line.substring(0, eq) : line;
                    if (Set.of("reconstruction", "toneMap", "autoExposure").contains(key)) continue;
                    require(nonEmptyString(messages, "voxlumen." + key), "Missing setting " + key);
                }
                for (String mode : List.of("native", "dlaa", "quality", "balanced", "performance", "ultra_performance")) {
                    require(messages.has("voxlumen.mode." + mode), "Missing mode " + mode);
                }
                for (String key : List.of("upscaler.native", "upscaler.dlss", "upscaler.dlss_rr", "upscaler.fsr",
                        "model", "dlss_preset.auto", "dlss_preset.j", "dlss_preset.k", "dlss_preset.l", "dlss_preset.m",
                        "dlss_preset.d", "dlss_preset.e", "dlss_preset.f", "fsr_version.auto", "fsr_version.fsr_2_3",
                        "fsr_version.fsr_3_1", "fsr_version.fsr_4_0", "fsr_version.fsr_4_1",
                        "frameGen.off", "frameGen.dlss_fg", "frameGen.fsr_fg", "reflex.off", "reflex.on", "reflex.on_boost", "reflex.fsr",
                        "section.frameGen", "section.rayTracing", "estimate.label", "multiplier.fixedValue", "page.quality.short",
                        "mode.native_aa", "multiplier.off", "multiplier.fixed",
                        "preset.high", "preset.low", "preset.builtin", "preset.readOnly",
                        "preset.import", "preset.export", "preset.keep", "preset.replace", "preset.choosing",
                        "preset.reading", "preset.writing", "preset.imported", "preset.exported", "preset.confirm",
                        "preset.invalid", "preset.unsupported", "preset.tooLarge", "preset.protected", "preset.changed", "preset.pickerFailed",
                        "preset.readFailed", "preset.writeFailed",
                        "lib.manage", "lib.selection.busy", "lib.selection.missing",
                        "lib.dialog.title", "lib.dialog.titleManage", "lib.dialog.count", "lib.dialog.source",
                        "lib.dialog.browse", "lib.dialog.paste", "lib.dialog.openFolder", "lib.dialog.dropHint",
                        "lib.dialog.downloadApply", "lib.dialog.skipApply", "lib.dialog.background", "lib.dialog.retryApply",
                        "lib.dialog.partial", "lib.dialog.importRejected", "lib.dialog.applyReady", "lib.dialog.waitApply",
                        "lib.dialog.pickerFailed", "lib.dialog.folderFailed", "lib.dialog.importedOne", "lib.dialog.imported",
                        "lib.dlss", "lib.dlss_rr", "lib.dlss_fg", "lib.fsr", "lib.fsr_fg")) {
                    require(nonEmptyString(messages, "voxlumen." + key), "Missing setting " + key);
                }
            }

            require("client".equals(mod.get("environment").getAsString()) && (minecraft + ".x").equals(mcDepends),
                    "Wrong game target");
            String mixinConfig = mod.getAsJsonArray("mixins").get(0).getAsString();
            JsonObject cfg = JsonParser.parseString(new String(entries.get(mixinConfig), StandardCharsets.UTF_8)).getAsJsonObject();
            String pkg = cfg.get("package").getAsString().replace('.', '/');
            JsonArray clientMixins = cfg.getAsJsonArray("client");
            require(cfg.has("plugin") && "dev.voxlumen.RendererPlugin".equals(cfg.get("plugin").getAsString())
                    && names.contains("dev/voxlumen/RendererPlugin.class")
                    && clientMixins.asList().stream().anyMatch(el -> "SodiumNoticeMixin".equals(el.getAsString())),
                    "Missing Sodium fallback or title warning");
            for (var shader : List.of("terrain.vsh", "terrain.fsh"))
                require(names.contains("assets/voxlumen/shaders/dh/" + shader), "Missing DH terrain shader " + shader);
            for (var name : List.of("DistantTerrain", "DistantHorizons", "DhMaterials", "SeedGenVulkanite",
                    "SgMaterials", "SgShader", "DistantMesh", "DistantFaces", "DistantOpaque", "DistantHeights", "SgHeightApi",
                    "SgHeightTiles", "DhHeightTiles", "mixin/VulkaniteDepthMixin", "mixin/sg/SgPipelineMixin",
                    "mixin/sg/SgPassMixin", "mixin/sg/SgMeshMixin", "mixin/sg/SgTileLifeMixin", "mixin/sg/SgTileDataMixin",
                    "mixin/sg/SgDetailMixin", "mixin/sg/SgFootprintMixin", "mixin/sg/SgAtlasMixin", "mixin/sg/SgArenaMixin", "SgFaceColors",
                    "mixin/sg/SgRunMixin", "mixin/sg/SgDrawMixin", "mixin/sg/SgSeamMixin", "mixin/sg/SgBiomeMixin",
                    "mixin/dh/DhTerrainMixin", "mixin/dh/DhFogMixin", "mixin/dh/DhHeightMixin"))
                require(names.contains("dev/voxlumen/" + name + ".class"), "Missing LOD bridge " + name);
            for (JsonElement el : clientMixins) {
                String name = el.getAsString();
                require(names.contains(pkg + "/" + name + ".class"), "Missing mixin " + name);
            }

            var entrypoints = mod.getAsJsonObject("entrypoints");
            var menu = entrypoints == null ? null : entrypoints.getAsJsonArray("sodium:config_api_user");
            require(menu != null && menu.size() == 1 && "dev.voxlumen.SodiumMenu::register".equals(menu.get(0).getAsString()),
                    "Missing or duplicate Sodium video settings entry");
            String sodiumConfig = "voxlumen.sodium.mixins.json";
            require(names.contains(sodiumConfig) && mod.getAsJsonArray("mixins").asList().stream()
                    .anyMatch(el -> sodiumConfig.equals(el.getAsString())), "Missing optional Sodium integration");
            var sodium = JsonParser.parseString(new String(entries.get(sodiumConfig), StandardCharsets.UTF_8)).getAsJsonObject();
            var hooks = sodium.getAsJsonArray("client").asList().stream().map(JsonElement::getAsString).toList();
            require(!sodium.get("required").getAsBoolean()
                    && "dev.voxlumen.RendererPlugin".equals(sodium.get("plugin").getAsString())
                    && "dev.voxlumen.compat.sodium".equals(sodium.get("package").getAsString())
                    && hooks.size() == 3 && hooks.containsAll(List.of("SodiumOutputMixin", "SodiumMeshingMixin", "SodiumManagerMixin")),
                    "Incorrect optional Sodium mixin descriptor");
            for (String hook : hooks) {
                require(names.contains("dev/voxlumen/compat/sodium/" + hook + ".class"), "Missing mixin " + hook);
            }

            int classCount = 0;
            ByteArrayOutputStream combined = new ByteArrayOutputStream();
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                if (!entry.getKey().endsWith(".class")) continue;
                byte[] c = entry.getValue();
                require(c.length >= 8
                        && (c[0] & 0xff) == 0xca && (c[1] & 0xff) == 0xfe
                        && (c[2] & 0xff) == 0xba && (c[3] & 0xff) == 0xbe
                        && (((c[6] & 0xff) << 8) | (c[7] & 0xff)) == 69,
                        "Class version mismatch: " + entry.getKey());
                combined.writeBytes(c);
                classCount++;
            }
            byte[] content = combined.toByteArray();
            for (String required : List.of("vkCmdBuildAccelerationStructuresKHR", "vkCmdDispatch", "vkCmdCopyBufferToImage", "vkCmdCopyImage")) {
                require(containsBytes(content, required.getBytes(StandardCharsets.US_ASCII)), "Missing RT path: " + required);
            }
            for (String forbidden : List.of("vkCmdDraw", "vkCreateGraphicsPipelines", "vkQueueWaitIdle", "vkDeviceWaitIdle")) {
                require(!containsBytes(content, forbidden.getBytes(StandardCharsets.US_ASCII)),
                        "Unexpected rendering or wait command " + forbidden);
            }
            System.out.println("Checked " + classCount + " Java 25 classes / " + clientMixins.size()
                    + " core mixins / " + hooks.size() + " Sodium mixins");

            Set<String> nativeFiles = new HashSet<>();
            byte[] bridge = entries.get("voxlumen/win64/voxlumen_ngx.dll");
            if (requireDlss) require(bridge != null, "Missing native DLSS bridge");
            if (bridge != null) {
                nativeFiles.addAll(List.of("voxlumen/win64/voxlumen_ngx.dll", "voxlumen/win64/ngx.sha256",
                        "voxlumen/win64/NVIDIA-RTX-SDK-LICENSE.txt"));
                byte[] hashFile = entries.get("voxlumen/win64/ngx.sha256");
                require(hashFile != null && sha256(bridge).equals(new String(hashFile, StandardCharsets.US_ASCII).trim()),
                        "NGX bridge");
                String baseVersion = modVersion.endsWith("-dev")
                        ? modVersion.substring(0, modVersion.length() - 4)
                        : modVersion;
                byte[] engine = ("VoxLumen-" + baseVersion + "\0").getBytes(StandardCharsets.US_ASCII);
                require(containsBytes(bridge, engine), "NGX bridge version mismatch, rebuild native components");
                require(entries.containsKey("voxlumen/win64/NVIDIA-RTX-SDK-LICENSE.txt"), "NVIDIA notice");
                System.out.println("NVIDIA NGX JNI bridge hash and notice OK");
            }

            byte[] fsr = entries.get("voxlumen/win64/voxlumen_fsr.dll");
            if (requireDlss) require(fsr != null, "Missing native FSR bridge");
            if (fsr != null) {
                nativeFiles.addAll(List.of("voxlumen/win64/voxlumen_fsr.dll", "voxlumen/win64/fsr.sha256"));
                byte[] hash = entries.get("voxlumen/win64/fsr.sha256");
                require(hash != null && sha256(fsr).equals(new String(hash, StandardCharsets.US_ASCII).trim()),
                        "FSR bridge hash");
                require(new String(entries.get("voxlumen/NOTICE.txt"), StandardCharsets.UTF_8)
                        .contains("Copyright (C) 2026 Advanced Micro Devices, Inc."), "AMD notice");
                System.out.println("AMD FidelityFX JNI bridge hash and notice OK");
            }

            byte[] nrd = entries.get("voxlumen/win64/voxlumen_nrd.dll");
            if (requireDlss) require(nrd != null, "Missing native NRD bridge");
            if (nrd != null) {
                nativeFiles.addAll(List.of("voxlumen/win64/voxlumen_nrd.dll", "voxlumen/win64/nrd.sha256",
                        "voxlumen/win64/NVIDIA-NRD-LICENSE.txt", "voxlumen/win64/MathLib-LICENSE.txt",
                        "voxlumen/win64/ShaderMake-LICENSE.txt"));
                byte[] hash = entries.get("voxlumen/win64/nrd.sha256");
                require(hash != null && sha256(nrd).equals(new String(hash, StandardCharsets.US_ASCII).trim()),
                        "NRD bridge hash");
                for (String method : List.of("create", "shader", "dispatches", "destroy")) {
                    require(containsBytes(nrd, ("Java_dev_voxlumen_Nrd_" + method).getBytes(StandardCharsets.US_ASCII)),
                            "Missing NRD entry point " + method);
                }
                for (String notice : List.of("NVIDIA-NRD-LICENSE.txt", "MathLib-LICENSE.txt", "ShaderMake-LICENSE.txt")) {
                    byte[] license = entries.get("voxlumen/win64/" + notice);
                    require(license != null && license.length > 0, "Missing NRD license " + notice);
                }
                System.out.println("NVIDIA NRD Vulkan bridge hash and notices OK");
            }

            for (String name : entries.keySet()) {
                if (name.startsWith("voxlumen/win64/") || name.toLowerCase(java.util.Locale.ROOT).endsWith(".dll")) {
                    require(nativeFiles.contains(name), "Unexpected native component " + name);
                }
            }

            Set<String> expectedShaders = new HashSet<>();
            for (String s : SHADERS) expectedShaders.add("voxlumen/" + s + ".spv");
            Set<String> actualShaders = new HashSet<>();
            for (String n : entries.keySet()) {
                require(!n.endsWith(".comp") && !n.endsWith(".glsl"), "Unexpected shader source " + n);
                if (n.endsWith(".spv")) actualShaders.add(n);
            }
            require(actualShaders.equals(expectedShaders), "Unexpected shader manifest: " + actualShaders);

            for (String shader : SHADERS) {
                byte[] raw = entries.get("voxlumen/" + shader + ".spv");
                require(raw != null && raw.length >= 4 && raw.length % 4 == 0
                        && Arrays.equals(raw, 0, 4, SPIRV_MAGIC, 0, 4), "Invalid SPIR-V: " + shader);
                if (validator != null) {
                    Path spv = tmp.resolve(shader + ".spv");
                    Files.write(spv, raw);
                    Process p = new ProcessBuilder(validator, "--target-env", "vulkan1.2", spv.toString())
                            .inheritIO().start();
                    require(p.waitFor() == 0, "spirv-val failed for " + shader);
                }
                System.out.println(shader + " bytes " + raw.length
                        + (validator != null ? " spirv-val OK" : " header only, spirv-val unavailable"));
            }
            System.out.println("SHA-256 " + sha256(Files.readAllBytes(jar)));
        } finally {
            try (var walk = Files.walk(tmp)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
        }
    }
}
