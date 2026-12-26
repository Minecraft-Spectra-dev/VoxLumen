package dev.voxlumen;

import java.util.Arrays;

/** Counts completed world-render calls. No generated frames or extrapolation from a GPU kernel. */
final class FrameStats {
    record Snapshot(int frames,double fps,double p99Millis) {}
    private long first,previous;
    private int count;
    private double gpuMs;
    void observeGpu(double millis) {
        if (millis>0 && Double.isFinite(millis)) gpuMs=gpuMs>0 ? .86*gpuMs+.14*millis : millis;
    }
    double gpuMs() { return gpuMs; }
    private final long[] durations = new long[8192];

    Snapshot sample(long nanos,boolean playing) {
        if (!playing) { previous=0; first=0; count=0; return null; }
        if (previous==0) { previous=first=nanos; return null; }
        long dt=nanos-previous;
        previous=nanos;
        if (dt<=0) return null;
        durations[count++]=dt;
        if (nanos-first<5_000_000_000L && count<durations.length) return null;
        Arrays.sort(durations,0,count);
        var snapshot=new Snapshot(count,count*1e9/(nanos-first),
                durations[(int)Math.ceil(.99*count)-1]*1e-6);
        first=nanos;
        count=0;
        return snapshot;
    }
}
