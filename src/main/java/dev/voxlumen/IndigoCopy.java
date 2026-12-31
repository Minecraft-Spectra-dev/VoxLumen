package dev.voxlumen;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;

/** Borrow one immutable Indigo mesh until the next write. No Fabric API dependency. */
public final class IndigoCopy {
    public static final String MESH = "net.fabricmc.fabric.impl.client.indigo.renderer.mesh.";

    public interface Holder {
        void vl$borrow(IndigoCopy copy);
    }

    private final Object source, mesh, emitter;
    private final int[] scratch, words;

    private IndigoCopy(Object source, Object mesh, Object emitter, int[] scratch, int[] words) {
        this.source = source;
        this.mesh = mesh;
        this.emitter = emitter;
        this.scratch = scratch;
        this.words = words;
    }

    public Object source() { return source; }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static final class Layout {
        final Class<?> immutable = Class.forName(MESH+"MeshImpl");
        final Class<?> cursor = Class.forName(MESH+"MutableMeshImpl$1");
        final Field owner = field(cursor,"this$0");
        final Field transform = field(cursor.getSuperclass(),"activeTransform");
        final Object identity = field(cursor.getSuperclass(),"NO_TRANSFORM").get(null);
        final Field data = field(immutable.getSuperclass(),"data");
        final Field limit = field(immutable.getSuperclass(),"limit");
        final Field target = field(cursor.getSuperclass().getSuperclass(),"data");
        final Field base = field(cursor.getSuperclass().getSuperclass(),"baseIndex");
        final Method clear = cursor.getSuperclass().getMethod("clear");
        final int stride = field(Class.forName(MESH+"EncodingFormat"),"TOTAL_STRIDE").getInt(null);

        Layout() throws ReflectiveOperationException {}
    }

    private static Layout layout() {
        try { return new Layout(); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError incompatible) { return null; }
    }
    private static final Layout LAYOUT = layout();

    public static boolean append(Object source, int[] words, int length, Object emitter) {
        Layout l = LAYOUT;
        if (l == null || source.getClass() != l.immutable || words.length != length
                || !(emitter instanceof Holder cursor) || emitter.getClass() != l.cursor)
            return false;
        try {
            if (l.transform.get(emitter) != l.identity) return false;
            Object mesh = l.owner.get(emitter);
            if (!(mesh instanceof Holder owner) || l.limit.getInt(mesh) != 0) return false;
            int[] dest = (int[])l.data.get(mesh);
            if (l.base.getInt(emitter) != 0 || l.target.get(emitter) != dest
                    || length > Integer.MAX_VALUE - l.stride) return false;
            // The writable cursor stays on its original scratch array. A later
            // emit may build its pending quad there without touching the source.
            l.clear.invoke(emitter);
            IndigoCopy copy = new IndigoCopy(source, mesh, emitter, dest, words);
            owner.vl$borrow(copy);
            cursor.vl$borrow(copy);
            l.data.set(mesh, words);
            l.limit.setInt(mesh, length);
            return true;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Indigo mesh append failed", failure);
        }
    }

    public void release(boolean discard) {
        Layout l = LAYOUT;
        try {
            int[] dest = scratch;
            if (!discard) {
                dest = Arrays.copyOf(words, words.length + l.stride);
                System.arraycopy(scratch, 0, dest, words.length, l.stride);
                l.target.set(emitter, dest);
                l.base.setInt(emitter, words.length);
            }
            l.data.set(mesh, dest);
            ((Holder)emitter).vl$borrow(null);
            ((Holder)mesh).vl$borrow(null);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Indigo mesh detach failed", failure);
        }
    }
}
