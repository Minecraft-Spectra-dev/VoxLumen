package dev.voxlumen;

import java.util.regex.Pattern;

/** VoxLumen version and JAR naming contract shared by build verification and offline checks. */
public final class ModArtifact {
    public static final Pattern SOURCE_VERSION =
            Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+(?:-(?:alpha|beta|rc)\\.[1-9][0-9]*)?");

    public record Identity(String id, String version, String archiveName) {}

    private ModArtifact() {}

    public static Identity resolve(String id, String sourceVersion, String minecraftTarget,
                                   String minecraftDepends, boolean dev) {
        if (!"voxlumen".equals(id) || !(minecraftTarget + ".x").equals(minecraftDepends)) {
            throw new IllegalArgumentException("Unexpected mod ID or Minecraft target in fabric.mod.json");
        }
        if (sourceVersion == null || !SOURCE_VERSION.matcher(sourceVersion).matches()) {
            throw new IllegalArgumentException(
                    "Invalid source version '" + sourceVersion + "'. Use -Pdev for snapshots.");
        }
        String packagedVersion = dev ? sourceVersion + "-dev" : sourceVersion;
        String archiveName = id + "-fabric-mc" + minecraftTarget + "-" + packagedVersion + ".jar";
        return new Identity(id, packagedVersion, archiveName);
    }

    public static void checkIdentity(String filename, String id, String packagedVersion,
                                     String minecraftDepends, String sourceVersion, String minecraftTarget) {
        boolean dev = packagedVersion != null && packagedVersion.endsWith("-dev");
        Identity expected = resolve("voxlumen", sourceVersion, minecraftTarget, minecraftDepends, dev);
        if (!expected.id().equals(id) || !expected.version().equals(packagedVersion)) {
            throw new IllegalArgumentException(
                    "Expected " + expected.id() + " version " + expected.version() + ", got " + id + " " + packagedVersion);
        }
        if (!expected.archiveName().equals(filename)) {
            throw new IllegalArgumentException(
                    "Expected archive name " + expected.archiveName() + ", got " + filename);
        }
    }
}
