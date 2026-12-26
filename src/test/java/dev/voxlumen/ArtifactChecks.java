package dev.voxlumen;

import java.util.List;

/** Verify VoxLumen version and archive naming contracts without an SDK or network access. */
final class ArtifactChecks {
    private ArtifactChecks() {}

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void expectFailure(Runnable op, String label) {
        try {
            op.run();
            throw new AssertionError("Expected rejection: " + label);
        } catch (IllegalArgumentException ignored) {
        }
    }

    static void run() {
        for (String version : List.of("0.2.0", "0.2.0-alpha.3", "0.2.0-beta.1", "0.2.0-rc.1")) {
            for (boolean dev : new boolean[]{false, true, true, false}) {
                var id = ModArtifact.resolve("voxlumen", version, "26.4", "26.4.x", dev);
                String expected = version + (dev ? "-dev" : "");
                check(expected.equals(id.version()), "Snapshot version " + expected);
                check(("voxlumen-fabric-mc26.4-" + expected + ".jar").equals(id.archiveName()),
                        "Archive name " + id.archiveName());
                ModArtifact.checkIdentity(id.archiveName(), id.id(), id.version(), "26.4.x", version, "26.4");
            }
        }
        for (String suffix : List.of("-dev", "-alpha", "-alpha.0", "-Beta.1", "-rc.1-dev", "-DLSS", "+local")) {
            expectFailure(() -> ModArtifact.resolve("voxlumen", "0.2.0" + suffix, "26.4", "26.4.x", true),
                    "invalid source version " + suffix);
        }
        var sample = ModArtifact.resolve("voxlumen", "0.2.0-alpha.3", "26.4", "26.4.x", true);
        for (String invalid : List.of(
                sample.archiveName().replace("-dev", ""),
                sample.archiveName().replace("-dev", "-dev.123abc"),
                sample.archiveName().replace("-dev", "-dev-dev"),
                sample.archiveName().replace(".jar", "-DLSS.jar"),
                sample.archiveName().replace("mc26.4", "mc26.4.x"))) {
            expectFailure(() -> ModArtifact.checkIdentity(
                    invalid, sample.id(), sample.version(), "26.4.x", "0.2.0-alpha.3", "26.4"),
                    "invalid archive name " + invalid);
        }
        expectFailure(() -> ModArtifact.checkIdentity(
                sample.archiveName(), sample.id(), sample.version(), "26.4.x", "0.2.0-alpha.4", "26.4"),
                "mismatched source version");
        System.out.println("  Artifact naming PASS: stages, -dev snapshots and rejection rules");
    }
}
