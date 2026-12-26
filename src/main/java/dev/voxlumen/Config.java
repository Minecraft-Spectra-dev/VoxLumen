package dev.voxlumen;

import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Immutable settings. Save on the client thread, then adopt the snapshot at a frame boundary. */
public record Config(Reconstruction reconstruction, int denoise, int samples, int bounces,
                     int sectionsPerFrame,int radius,int memoryMiB,int dynamicQuads,boolean diagnostics) {
    public static final Logger LOG = LoggerFactory.getLogger("VoxLumen");
    private static volatile Config active;
    static Path path() { return FabricLoader.getInstance().getConfigDir().resolve("voxlumen.properties"); }
    public static Config current() {
        Config c=active;
        if (c!=null) return c;
        synchronized(Config.class) {
            if (active!=null) return active;
            var p=new Properties();
            try {
                var target=path();
                if (Files.isRegularFile(target)) {
                    try (var r=Files.newBufferedReader(target)) { p.load(r); }
                } else defaults().write(target);
            } catch(IOException|IllegalArgumentException ex) {
                LOG.warn("Could not load VoxLumen settings",ex);
            }
            return active=parse(p);
        }
    }
    public static Config defaults() { return parse(new Properties()); }
    public static synchronized void apply(Config value) throws IOException {
        value.write(path());
        active=value;
    }
    public static Config parse(Properties p) {
        // 0.1.2 forced Ultra Performance on by default. Preserve an explicit native choice.
        var mode=Reconstruction.parse(p.getProperty("reconstruction",
            "false".equalsIgnoreCase(p.getProperty("dlssUltraPerformance"))?"NATIVE":"QUALITY"));
        int spp=number(p,"samples",1,1,4);
        return new Config(mode,number(p,"denoise",2,0,2),spp==3?2:spp,
            number(p,"bounces",2,1,5),number(p,"sectionsPerFrame",6,1,32),
            number(p,"radius",10,3,32),number(p,"terrainMiB",1024,128,4096),
            number(p,"dynamicQuads",32768,1024,131072), Boolean.parseBoolean(p.getProperty("diagnostics","true")));
    }
    private static int number(Properties p,String key,int def,int lo,int hi) {
        try {return Math.clamp(Integer.parseInt(p.getProperty(key,"").strip()),lo,hi);}
        catch(NumberFormatException ex) {return def;}
    }
    void write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        var temp=Files.createTempFile(file.getParent(),"voxlumen-",".tmp");
        try {
            Files.writeString(temp,"""
                    # VoxLumen. Editable under Video Settings. Minecraft draws the HUD.
                    # NATIVE, DLAA, QUALITY, BALANCED, PERFORMANCE, ULTRA_PERFORMANCE
                    reconstruction=%s
                    # 0 off, 1 standard, 2 strong. Samples per pixel 1, 2 or 4.
                    denoise=%d
                    samples=%d
                    bounces=%d
                    sectionsPerFrame=%d
                    radius=%d
                    terrainMiB=%d
                    dynamicQuads=%d
                    diagnostics=%s
                    """.formatted(reconstruction,denoise,samples,bounces,sectionsPerFrame,radius,memoryMiB,dynamicQuads,diagnostics),
                StandardCharsets.UTF_8);
            try { Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
            catch(AtomicMoveNotSupportedException e) { Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
