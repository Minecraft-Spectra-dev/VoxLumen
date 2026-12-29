package dev.voxlumen;

import net.fabricmc.loader.api.ModContainer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.DLOAD;
import static org.objectweb.asm.Opcodes.DMUL;

/** Only the upload observers depend on this SGVK build's internal mesh format. */
public final class SgHeightApi {
    public static final String MESH = "mobius.sgvulkanite.p9fa5ddee.CfMlcocLai$NGEunKHWwz";
    public static final String RENDERER = "mobius.sgvulkanite.pecf44813.CjoUiwEvio";
    public static final String BIOMES = "mobius.sgvulkanite.p450d8cfc.CjEChPMJyI";
    public static final String SEAM = "mobius.sgvulkanite.pecf44813.CQqBiivJAe";
    public static final String ATLAS = "mobius.sgvulkanite.pecf44813.FaceAtlas";
    public static final String RUN = RENDERER + "$NVcurQHKBi";
    public static final String DRAW = "draw(Lmobius/sgvulkanite/pecf44813/CjoUiwEvio$NblnKZCGxc;"
            + "Ljava/util/List;Ljava/util/List;Ljava/util/List;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;J)V";
    public static final String MASKS = "setTileMasks(Lit/unimi/dsi/fastutil/longs/Long2IntMap;"
            + "Lit/unimi/dsi/fastutil/longs/Long2IntMap;)V";
    private static final String SOURCE = "Lmobius/sgvulkanite/p2a783ffa/CoMrYhAuEr";
    public static final String UPLOAD = "upload(" + SOURCE + ";I)I";
    private static final String TILE = SOURCE + "$NCekUKrcBH;";
    public static final String STAGE = "stageTile(" + TILE + ")V";
    public static final String SLOT = TILE + "slot()I";
    public static final String MIPS = "mipChain(" + TILE + "[[[I)[[[I";

    public static final String DETAIL = "mobius.sgvulkanite.pecf44813.CeqVIzJzNk";
    public static final String TILES = "mobius.sgvulkanite.p450d8cfc.CQMcOxGiDU";
    public static final String WALK = "mEMxYhZIeN(DDDLorg/joml/Matrix4f;DDDDFJII)V";
    public static final String SIZE = "moEgJZpIHQ(IDDIDDDZ)D";
    public static final int PROJECTED_WIDTH = 26;

    private SgHeightApi() {}

    // The seam hook relies on draw ordering as well as the signature. Limit
    // it to the inspected 0.1.0 class, even if another build reuses its name.
    static boolean knownSeam(ModContainer mod) {
        return known(mod, SEAM, "e3dfba78a2d5c629b29040f2bd3c50dbf081bcaf8f9e7c7b0e41afa3550c4ad1");
    }

    // The worker shortcut depends on how this build publishes and
    // invalidates its per-biome position-dependence flags.
    static boolean knownBiomes(ModContainer mod) {
        return known(mod, BIOMES, "4866fc72125bc40d8fa199049bd232a2cd94087503a4277830c282a40da889e2");
    }

    // Only this renderer schedules a single outstanding arena, with a
    // supplier that just creates a buffer and carries no thread-local state.
    static boolean knownArenas(ModContainer mod) {
        return known(mod, RENDERER, "d5d6f94bcff7c5c8b6b456ed9c2f28d3ebf4a0cabef9062ae63e3353eeb3e483")
                && known(mod, "mobius.sgvulkanite.pecf44813.CDWAdpDxRb",
                        "ffce136b0003820002e5dcdda30032b72d750be7ccc345ef9c3fe2d112dce1d0");
    }

    private static boolean known(ModContainer mod, String type, String expected) {
        var file = mod.findPath(type.replace('.', '/') + ".class");
        if (file.isEmpty()) return false;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.get()));
            return HexFormat.of().formatHex(hash).equals(expected);
        } catch (IOException | NoSuchAlgorithmException | RuntimeException ignored) {
            return false;
        }
    }

    // Probe class resources before Mixin loads its targets. Other builds still use the public draw API.
    static boolean supports(ModContainer mod) {
        if (!"0.1.0+mc26.4".equals(mod.getMetadata().getVersion().getFriendlyString())) return false;
        try {
            return matches(mod, MESH, "isEmpty()Z", "key()J", "opaque()[I", "translucent()[I", "faceCounts()[I", "packY()I")
                    && matches(mod, RENDERER, "putBiomes(J[B)V", "removeBiomes(J)V", "close()V", "packedOpaque()Z");
        } catch (IOException | RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    // SGVK reads the slot before building the mip chain, even when local debug symbols are absent.
    // Keep it optional so the terrain and water observers survive a different atlas layout.
    static boolean hasFaceAtlas(ModContainer mod) {
        var path = ATLAS.replace('.', '/');
        var file = mod.findPath(path + ".class");
        if (file.isEmpty()) return false;
        try (var input = Files.newInputStream(file.get())) {
            var node = new ClassNode();
            new ClassReader(input).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (node.methods.stream().noneMatch(m -> UPLOAD.equals(m.name + m.desc))
                    || !matches(mod, RUN, "ox()I", "oz()I", "width()I", "owner()Ljava/lang/Object;")
                    || !matches(mod, RENDERER, DRAW, MASKS, "GHOST:Ljava/lang/Object;")) return false;
            for (var method : node.methods) {
                if (!STAGE.equals(method.name + method.desc)) continue;
                boolean slot = false;
                for (var op : method.instructions) {
                    if (!(op instanceof MethodInsnNode call)) continue;
                    if (SLOT.equals("L" + call.owner + ";" + call.name + call.desc)) slot = true;
                    if (path.equals(call.owner) && MIPS.equals(call.name + call.desc)) return slot;
                }
            }
        } catch (IOException | RuntimeException | LinkageError ignored) {}
        return false;
    }

    // Only capture the local on builds where it actually feeds sqrt(width * height).
    static boolean hasProjectedWidth(ModContainer mod) {
        var file = mod.findPath(TILES.replace('.', '/') + ".class");
        if (file.isEmpty()) return false;
        try (var input = Files.newInputStream(file.get())) {
            var node = new ClassNode();
            new ClassReader(input).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            for (var method : node.methods) {
                if (!SIZE.equals(method.name + method.desc)) continue;
                for (var op : method.instructions) {
                    if (op instanceof MethodInsnNode call && call.owner.equals("java/lang/Math") && call.name.equals("sqrt")) {
                        var product = op.getPrevious();
                        return product.getOpcode() == DMUL && product.getPrevious().getOpcode() == DLOAD
                                && product.getPrevious().getPrevious() instanceof VarInsnNode width
                                && width.getOpcode() == DLOAD && width.var == PROJECTED_WIDTH;
                    }
                }
            }
        } catch (IOException | RuntimeException | LinkageError ignored) {}
        return false;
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
            for (var field : node.fields)
                if ((field.access & (ACC_PUBLIC | ACC_STATIC)) == (ACC_PUBLIC | ACC_STATIC))
                    needed.remove(field.name + ":" + field.desc);
            return needed.isEmpty();
        }
    }
}
