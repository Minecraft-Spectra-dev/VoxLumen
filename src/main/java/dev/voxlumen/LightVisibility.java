package dev.voxlumen;

import java.nio.ByteBuffer;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;

/**
 * A broad phase for many shadow rays aimed at the same local lights. It has
 * its own acceleration structure so it cannot affect the order of real hits.
 * Each instance belongs to a retired frame slot, just like the dynamic BLAS.
 */
final class LightVisibility implements AutoCloseable {
    static final int STRIDE = 32;
    private static final int LIMIT = 131072, GROUPS = LIMIT / 64 + 384;
    private final Accel.Reusable terrain, actors, top;
    private Gpu.Buffer groups, instance, boxes;
    private int count, idle, sections, builtSections;
    private long terrainAddress, anchoredRoot;
    static final int REGION_BYTES = 32 + MovingCasters.BYTES;
    private final MovingCasters movers = new MovingCasters();
    private boolean grouped;
    private Accel.Structure[] meshes;
    private int[] instances;
    // Descriptor bytes whose static bounds and owner IDs still match the
    // resident GPU table. Moving geometry is always outside this prefix.
    private int cleanBytes, terrainBytes;
    private Vec3 anchor;
    private float dx, dy, dz;
    long root;
    boolean broad;

    LightVisibility(Accel accel) {
        terrain = accel.new Reusable();
        actors = accel.new Reusable();
        top = accel.new Reusable();
    }

    // Bound the actual uploaded geometry, not the nominal section. Resource
    // packs can move faces outside their block and even outside the section.
    static float radius(ByteBuffer data, int first, int quads) {
        float r = 0;
        for (int i = first, end = first + Geometry.QUAD * quads; i < end; i += Geometry.STRIDE) {
            float x = Math.abs(data.getFloat(i)-8), y = Math.abs(data.getFloat(i+4)-8), z = Math.abs(data.getFloat(i+8)-8);
            r = Math.max(r, Math.max(x, Math.max(y, z)));
        }
        return r;
    }

    static boolean nearby(float x, float y, float z, float radius) {
        // Receivers in the 32-block cube, a 15-block light radius and room
        // for both the disk samples and the width of the receiver patch.
        float d = Math.max(Math.abs(x+8), Math.max(Math.abs(y+8), Math.abs(z+8)));
        return d <= 32 + radius;
    }

    // The static index covers one extra block on every side. Only translate
    // the instance inside that margin, never accumulate successive shifts.
    static boolean covers(Vec3 anchor, Vec3 eye) {
        return Math.abs(anchor.x-eye.x) < 1 && Math.abs(anchor.y-eye.y) < 1 && Math.abs(anchor.z-eye.z) < 1;
    }

    Vec3 begin(Gpu gpu, Vec3 eye) {
        idle = count = sections = terrainBytes = 0;
        grouped = false;
        if (groups == null) {
            groups = gpu.upload(GROUPS * STRIDE, Gpu.STORAGE);
            meshes = new Accel.Structure[GROUPS];
            instances = new int[GROUPS];
        }
        groups.mapped.clear();
        if (anchor == null || !covers(anchor, eye)) {
            anchor = eye;
            terrainAddress = 0;
            cleanBytes = 0;
        }
        dx = (float)(anchor.x-eye.x);
        dy = (float)(anchor.y-eye.y);
        dz = (float)(anchor.z-eye.z);
        return anchor;
    }

    // A terrain BLAS belongs to one immutable mesh at one section node.
    // Unlike a device address, its Java identity cannot be recycled. Match
    // the nearby meshes in order, independently of distant chunk churn.
    boolean addTerrain(Accel.Structure mesh, long address, int id, int faces, int opaque, float x, float y, float z) {
        if (sections == meshes.length) return false;
        if (meshes[sections] != mesh) terrainAddress = 0;
        int end = groups.mapped.position() + Math.ceilDiv(faces,64)*STRIDE;
        if (end <= cleanBytes && meshes[sections] == mesh && instances[sections] == id) {
            groups.mapped.position(end);
            count += faces;
        } else if (!add(address, id, faces, opaque, x, y, z, true)) return false;
        meshes[sections] = mesh;
        instances[sections++] = id;
        terrainBytes = end;
        return true;
    }

    boolean rebuildTerrain() {
        return terrainAddress == 0 || sections != builtSections;
    }

    boolean groupActors(ByteBuffer vertices, int faces) {
        grouped = movers.collect(vertices, faces);
        return grouped;
    }

    void skip() {
        if (groups != null && ++idle >= 64) close();
    }

    // One descriptor per workgroup. The output is densely packed, including
    // sections with fewer than 64 faces. A partial index cannot prove a miss.
    boolean add(long address, int id, int faces, int opaque, float x, float y, float z) {
        return add(address, id, faces, opaque, x, y, z, false);
    }

    private boolean add(long address, int id, int faces, int opaque, float x, float y, float z, boolean terrain) {
        ByteBuffer out = groups.mapped;
        if (faces > LIMIT-count || Math.ceilDiv(faces,64)*STRIDE > out.remaining()) return false;
        // Invalidate on the first overwrite, even if a later allocation or
        // section fails and this frame falls back to individual shadows.
        cleanBytes = Math.min(cleanBytes, out.position());
        for (int first = 0; first < faces; first += 64) {
            int n = Math.min(64, faces-first);
            out.putLong(address + (long)first*Geometry.QUAD).putInt(count).putInt((id<<8)|n);
            // shadow_bounds needs the original quad number to recover atlas
            // coordinates. A zero high field excludes the combined actor list.
            int firstQuad = terrain ? first + 1 : 0;
            out.putFloat(x).putFloat(y).putFloat(z).putInt((firstQuad << 8) | Math.clamp(opaque-first, 0, n));
            count += n;
        }
        return true;
    }

    void build(VkCommandBuffer cmd, Gpu gpu, Accel accel, long layout, long shader, int moving) {
        if (count == moving) return;
        if (boxes == null || boxes.bytes < count*STRIDE) {
            int capacity = Math.min(LIMIT, count + Math.max(4096,count/4));
            var larger = gpu.buffer(capacity*STRIDE, Gpu.STORAGE | Gpu.INPUT);
            if (boxes != null) boxes.close();
            boxes = larger;
            cleanBytes = 0;
        }
        try (var s = MemoryStack.stackPush()) {
            // The BLAS only captures the six bounds floats. Renumbered
            // owners need new side data even without a terrain rebuild.
            int dirty = groups.mapped.position()-cleanBytes;
            if (dirty > 0) {
                vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,shader);
                vkCmdPushConstants(cmd,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,s.longs(groups.address+cleanBytes,boxes.address));
                vkCmdDispatch(cmd,dirty/STRIDE,1,1);
                Gpu.barrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
            }
            cleanBytes = terrainBytes;
            int terrainFaces = count - moving;
            if (rebuildTerrain()) {
                anchoredRoot = 0;
                var build = accel.new Build(s,terrainFaces,STRIDE);
                var blas = terrain.fit(build);
                build.record(cmd,blas,boxes.address);
                terrainAddress = blas.address;
                if (sections < builtSections) java.util.Arrays.fill(meshes,sections,builtSections,null);
                builtSections = sections;
            }
            if (instance == null) instance = gpu.upload(128, Gpu.INPUT);
            // The grouped path keeps the terrain TLAS at its original anchor.
            // Move the broad-phase ray into that frame, never the actor bounds.
            if (grouped) {
                if (anchoredRoot == 0) {
                    Accel.writeInstance(instance.mapped.clear(), 0, 1, terrainAddress, 0, 0, 0);
                    Accel.bottomReady(cmd);
                    anchoredRoot = accel.rebuild(cmd, top, true, 1, instance.address).address;
                }
                root = anchoredRoot;
                return;
            }
            anchoredRoot = 0;
            Accel.writeInstance(instance.mapped.clear(),0,1,terrainAddress,dx,dy,dz);
            // The custom index is the first box of this instance. Actor
            // geometry is always current and never inherits the camera shift.
            if (moving > 0) {
                var build = accel.new Build(s,moving,STRIDE);
                var blas = actors.fit(build);
                build.record(cmd,blas,boxes.address + (long)terrainFaces*STRIDE);
                Accel.writeInstance(instance.mapped,terrainFaces,1,blas.address,0,0,0);
            }
            var world = accel.new Build(s,true,moving > 0 ? 2 : 1,0,true);
            var tlas = top.fit(world);
            Accel.bottomReady(cmd);
            world.record(cmd,tlas,instance.address);
            root = tlas.address;
        }
    }

    // All workgroups consult this header. Keep it with the device-local
    // cells so neither the ordinary nor the grouped path reads host memory.
    ByteBuffer region(MemoryStack stack) {
        var data = stack.malloc(REGION_BYTES);
        data.putLong(boxes.address).putInt(grouped ? movers.count() : 0).putInt(0);
        if (grouped) {
            data.putFloat(dx).putFloat(dy).putFloat(dz).putInt(0);
            movers.write(data);
        } else data.putLong(0).putLong(0);
        return data.flip();
    }

    // Only static opaque rectangles are candidates. Apply the same
    // camera-relative translation as the terrain instance in build().
    void writeFaces(ByteBuffer target, int rows) {
        target.putLong(boxes.address).putInt(count).putInt(rows);
        target.putFloat(dx).putFloat(dy).putFloat(dz).putInt(0);
    }

    @Override public void close() {
        top.close();
        terrain.close();
        actors.close();
        if (instance != null) instance.close();
        if (boxes != null) boxes.close();
        if (groups != null) groups.close();
        instance = boxes = groups = null;
        meshes = null;
        instances = null;
        cleanBytes = 0;
        anchor = null;
        builtSections = 0;
        anchoredRoot = terrainAddress = root = 0;
    }
}
