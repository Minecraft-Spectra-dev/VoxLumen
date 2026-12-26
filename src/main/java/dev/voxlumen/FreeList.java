package dev.voxlumen;

import java.util.TreeMap;

/** 256-byte aligned offsets for AS objects. The owner retires allocations after GPU completion. */
public final class FreeList {
    private final TreeMap<Integer,Integer> holes = new TreeMap<>();
    private final int capacity;
    public FreeList(int size) {
        if (size <= 0 || size % 256 != 0) throw new IllegalArgumentException("Unaligned arena");
        capacity = size;
        holes.put(0,size);
    }
    public static int padded(long bytes) {
        if (bytes<=0 || bytes>Integer.MAX_VALUE-255) throw new IllegalArgumentException("Invalid allocation");
        return ((int)bytes+255)&-256;
    }
    public int take(int bytes) {
        int size = padded(bytes);
        for (var e : holes.entrySet()) {
            int length = e.getValue();
            if (length < size) continue;
            int offset = e.getKey();
            holes.remove(offset);
            if (length > size) holes.put(offset+size,length-size);
            return offset;
        }
        return -1;
    }
    public void give(int offset, int bytes) {
        int size = padded(bytes);
        var prev = holes.floorEntry(offset);
        var next = holes.ceilingEntry(offset);
        if (offset < 0 || offset % 256 != 0 || offset>capacity-size ||
            prev != null && prev.getKey()+prev.getValue() > offset ||
            next != null && next.getKey() < offset+size) throw new IllegalStateException("Overlapping free");
        if (prev != null && prev.getKey()+prev.getValue() == offset) {
            offset = prev.getKey();
            size += prev.getValue();
            holes.remove(offset);
        }
        if (next != null && offset+size == next.getKey()) {
            size += next.getValue();
            holes.remove(next.getKey());
        }
        holes.put(offset,size);
    }
    public boolean empty() { return holes.size()==1 && holes.get(0)!=null && holes.get(0)==capacity; }
}
