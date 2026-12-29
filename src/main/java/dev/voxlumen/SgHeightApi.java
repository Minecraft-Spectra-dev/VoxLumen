package dev.voxlumen;

import net.fabricmc.loader.api.ModContainer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;

import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;

/** Only the upload observers depend on this SGVK build's internal mesh format. */
public final class SgHeightApi {
    public static final String MESH = "mobius.sgvulkanite.p9fa5ddee.CfMlcocLai$NGEunKHWwz";
    public static final String RENDERER = "mobius.sgvulkanite.pecf44813.CjoUiwEvio";

    public static final String DETAIL = "mobius.sgvulkanite.pecf44813.CeqVIzJzNk";

    private SgHeightApi() {}

    // Probe class resources before Mixin loads its targets. Other builds still use the public draw API.
    static boolean supports(ModContainer mod) {
        if (!"0.1.0+mc26.4".equals(mod.getMetadata().getVersion().getFriendlyString())) return false;
        try {
            return matches(mod, MESH, "isEmpty()Z", "key()J", "opaque()[I", "faceCounts()[I", "packY()I")
                    && matches(mod, RENDERER, "putBiomes(J[B)V", "removeBiomes(J)V", "close()V", "packedOpaque()Z");
        } catch (IOException | RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    private static boolean matches(ModContainer mod, String type, String... signatures) throws IOException {
        var file = mod.findPath(type.replace('.', '/') + ".class");
        if (file.isEmpty()) return false;
        try (var input = Files.newInputStream(file.get())) {
            var node = new ClassNode();
            new ClassReader(input).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            var needed = new HashSet<>(List.of(signatures));
            for (var method : node.methods)
                if ((method.access & (ACC_PUBLIC | ACC_STATIC)) == ACC_PUBLIC) needed.remove(method.name + method.desc);
            return needed.isEmpty();
        }
    }
}
