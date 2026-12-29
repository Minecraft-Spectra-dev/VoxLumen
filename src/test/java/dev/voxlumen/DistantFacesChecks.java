package dev.voxlumen;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;

final class DistantFacesChecks {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void run() {
        int top = 1 << 24 | 4094 << 10, east = 5 << 24 | 4091 << 10, south = 3 << 24 | 4089 << 10;
        int[] records = {top | 30 << 5 | 30, 0x39aabbcc, 33,
                east | 30 << 5 | 31, 0x3d334455, 65, south | 31 << 5 | 30, 0x3b112233, 129};
        var scratch = new DistantFaces.Scratch();
        var tile = new DistantFaces.Tile(-1, -1, 0, 0, records, scratch);
        check(tile.faces.length == 12, "Merged wall bounds");
        check(tile.faces[0] == -2 && tile.faces[1] == -2 && tile.faces[2] == (top | 33)
                && tile.faces[3] == records[1], "Negative tile origin and packed span");
        int[] c = tile.columns;
        check(c[0] == 1025 && c[990] == c[0] && c[991] - c[990] == 1
                && c[992] - c[991] == 2 && c[1023] - c[1022] == 2
                && c[1024] == c.length && c.length == 1025 + 8, "Last row and column coverage");
        int end = c[1023];
        check(c[end] == top && c[end + 1] == (east | 2) && c[end + 2] == (south | 4),
                "Top and both wall spans survive in the last column");

        var view = ByteBuffer.allocate(Frame.HEADER).order(ByteOrder.nativeOrder());
        view.putFloat(0, 1).putFloat(20, 1).putFloat(40, 1);
        view.putFloat(12, .09f).putFloat(28, .05f).putFloat(44, 128);
        view.putInt(Frame.WEATHER_OFFSET + 16, -16).putInt(Frame.WEATHER_OFFSET + 20, -240);
        view.putFloat(Frame.VIEW_BYTES - 56, -2);
        var source = new DistantFaces();
        source.put(-1, -7, 0, records); // near
        source.put(10, -1, 0, records); // off axis
        source.put(-1, 80, 0, records); // unresolved
        source.put(-1, -1, 0, records);
        // A different visible set must not resize either slot on a turn.
        view.putInt(Frame.DIMENSIONS + 8, 3840).putInt(Frame.DIMENSIONS + 12, 2160)
                .putInt(Frame.EFFECTS, DistantTerrain.ENABLED).putInt(Frame.DISTANT + 12, DistantTerrain.SG_MATERIALS);
        try (var mesh = new DistantMesh(new Accel(null))) {
            int projection = mesh.plan(view);
            mesh.faces(source);
            int capacity = mesh.plan(view);
            view.putFloat(40, -1);
            check(capacity == projection + DistantFaces.MAX_FACES && mesh.plan(view) == capacity,
                    "Projection-only and exact geometry index bounds");
            view.putFloat(40, 1);
        }
        view.putInt(Frame.DIMENSIONS + 12, 0);
        var frame = new DistantFaces.Selection();
        check(frame.plan(source, view, 192) == 3, "Only resolved distant faces in view");
        var data = IntBuffer.allocate(frame.bytes() / Integer.BYTES);
        frame.upload(data);
        int slot = ((-73856093 ^ -19349663) & (DistantFaces.BUCKETS - 1)) * 4;
        int base = data.get(slot + 2);
        check(data.position() == data.capacity() && data.get(slot) == -1 && data.get(slot + 1) == -1
                && base == DistantFaces.HEADER + 12 && data.get(base + data.get(base + 1023)) == top,
                "GPU header points past face records to relative column offsets");
        data.rewind();
        frame.plan(source, view, 192);
        frame.upload(data);
        check(data.position() == 0, "Unchanged frame reuses the upload");
        records[1] = 0x39010203;
        source.put(-1, -1, 0, records);
        check(frame.plan(source, view, 192) == 3, "Same-size replacement");
        frame.upload(data);
        check(data.get(DistantFaces.HEADER + 3) == records[1], "Replacement invalidates cached faces");
        frame.reset();
        var fresh = IntBuffer.allocate(data.capacity());
        frame.upload(fresh);
        check(fresh.get(DistantFaces.HEADER + 3) == records[1], "New frame buffer needs an upload");
        source.remove(DistantHeights.key(-1, -1, 0));
        check(frame.plan(source, view, 192) == 0, "Evicted tile cannot remain selected");

        // Keep only the north-east quarter of a parent. The top crosses
        // both seams, the Z and X walls each cross one. Wall heights stay unscaled.
        int[] parent = {top | 14 << 5 | 14, 1, 99, south | 13 << 5 | 14, 2, 131, east | 14 << 5 | 17, 3, 163};
        int[] clipped = {top | 14 << 5 | 16, 1, 33, south | 13 << 5 | 16, 2, 129, east | 14 << 5 | 17, 3, 161};
        DistantFaces.clip(parent, 13, scratch.clipped);
        check(Arrays.equals(scratch.clipped.toIntArray(), clipped), "Child cuts through a merged parent");
        var hidden = new DistantFaces.Tile(-1, -1, 1, 15, parent, scratch);
        check(hidden.faces.length == 0 && hidden.columns.length == 1025 && hidden.columns[0] == 1025
                && tile.columns[1024] == 1033, "Reused scratch drops stale faces and preserves cached columns");
        source.put(-1, -1, 1, parent);
        source.beginList();
        check(frame.plan(source, view, 192) == 0, "Resident but unpublished tile");
        source.show(DistantHeights.key(-1, -1, 1), 13);
        check(frame.plan(source, view, 192) == 3 && frame.levels() == 2, "Visible parent quadrant");
        var coarse = IntBuffer.allocate(frame.bytes() / 4);
        frame.upload(coarse);
        check(coarse.get(DistantFaces.HEADER) == -32 && coarse.get(DistantFaces.HEADER + 1) == -36
                && coarse.get(DistantFaces.HEADER + 2) == (top | 1 << 27 | 33), "Coarse origin and grid spacing");
        source.put(-1, -1, 1, parent);
        check(frame.plan(source, view, 192) == 3, "Replaced mesh preserves the published mask");
        source.beginList();
        check(frame.plan(source, view, 192) == 0, "Old draw list cannot leak across frames");
        source.show(DistantHeights.key(-1, -1, 1), 15);
        check(frame.plan(source, view, 192) == 0, "Fully replaced parent");
        var child = DistantHeights.key(-1, -1, 0);
        source.put(-1, -1, 0, records);
        source.show(child, 0);
        source.show(child, 0);
        source.remove(DistantHeights.key(-1, -1, 1));
        check(frame.plan(source, view, 192) == 3, "One draw per tile after parent eviction");
        source.remove(child);
        check(frame.plan(source, view, 192) == 0, "Eviction removes the relocated child");

        // At a normal 90 degree vertical FOV, 192 projection rows alone
        // would reject the entire domain outside an 8-chunk render distance.
        view.putFloat(12, 16f/9f).putFloat(28, 1).putInt(Frame.DIMENSIONS + 12, 1080);
        source.clear();
        source.put(-1, -1, 0, records);
        source.put(-1, 8, 1, parent);
        check(frame.plan(source, view, 192) == 6 && frame.levels() == 3, "Resolved full and coarse shadow casters");

        // A turn away and back is not a mesh upload. SGVK can keep drawing
        // the same data after a full cache of unrelated offscreen uploads.
        var churn = new DistantFaces(16384);
        churn.put(-1, -1, 0, records);
        check(frame.plan(churn, view, 192) == 3, "Initial wall under memory pressure");
        churn.beginList();
        for (int i = 0; i < 700; i++) churn.put(200 + i, 20, 0, records);
        churn.beginList();
        churn.show(child, 0);
        check(frame.plan(churn, view, 192) == 3, "Revisited wall lost its secondary surfaces");
        churn.remove(child);
        check(frame.plan(churn, view, 192) == 0, "Retention must respect provider unload");
    }
}
