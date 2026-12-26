package dev.voxlumen;

import java.util.*;

/** Shared GPU pages avoid an individual device allocation for every 16x16x16 section. */
final class Arena implements AutoCloseable {
    static final int PAGE = 16 << 20;
    final Gpu gpu;
    private final long limit;
    private long reserved;
    private final List<Page> pages = new ArrayList<>();
    record Page(Gpu.Buffer buffer, FreeList free) {}
    record Slice(Page page,int offset,int size) {
        long address() { return page.buffer.address + offset; }
        Gpu.Buffer buffer() { return page.buffer; }
        void release() { page.free.give(offset,size); }
    }
    Arena(Gpu gpu,int mib) { this.gpu=gpu; limit=(long)mib<<20; }
    Slice allocate(long bytes) {
        int size=FreeList.padded(bytes);
        for (var page:pages) {
            int offset=page.free.take(size);
            if (offset>=0) return new Slice(page,offset,size);
        }
        int capacity=Math.max(PAGE,size);
        if (reserved+capacity>limit) {
            pages.removeIf(page -> {
                if (!page.free.empty()) return false;
                page.buffer.close();
                reserved-=page.buffer.bytes;
                return true;
            });
            if (reserved+capacity>limit) return null;
        }
        var page=new Page(gpu.buffer(capacity,Gpu.AS|Gpu.INPUT|Gpu.STORAGE|Gpu.COPY),new FreeList(capacity));
        pages.add(page);
        reserved+=capacity;
        return new Slice(page,page.free.take(size),size);
    }
    @Override public void close() {
        pages.forEach(p -> p.buffer.close());
        pages.clear();
        reserved=0;
    }
}
