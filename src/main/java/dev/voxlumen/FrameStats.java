package dev.voxlumen;

import java.util.Arrays;

/** World renders and successful presentations use the same time window, with independent counts. */
final class FrameStats {
    enum Stage {
        SCENE, SKY, CLOUDS, WAVES, VOLUME, TRACE, INDIRECT, LOCAL, SCATTER, RESOLVE,
        METER_WEATHER, RECONSTRUCT, COPY, FG_INPUT
    }
    private static final Stage[] STAGES=Stage.values();
    static final int QUERIES=STAGES.length+1;
    record Snapshot(int frames,double fps,double p99Millis,double presentedFps,double gpuMean,String stages) {}
    private long first,previous,firstPresented;
    private int count,gpuCount,generation;
    private double gpuMs,gpuTotal;
    private final double[] totals=new double[STAGES.length];
    void observeGpu(double millis) {
        if (millis>0 && Double.isFinite(millis)) gpuMs=gpuMs>0 ? .86*gpuMs+.14*millis : millis;
    }
    // Query results become available only after the owning submission retires.
    // Always use the same set of frames for all stage averages, including zero-cost passes.
    void observeStages(java.nio.LongBuffer results,int timeBits,float nsPerTick) {
        if (previous==0) return;
        long mask=-1L >>> (64-timeBits);
        double scale=nsPerTick*1e-6;
        for(int i=0;i<STAGES.length;i++) totals[i]+=((results.get(i+1)-results.get(i))&mask)*scale;
        gpuTotal+=((results.get(STAGES.length)-results.get(0))&mask)*scale;
        gpuCount++;
    }
    private String stages() {
        if(gpuCount==0) return "N/A";
        var line=new StringBuilder();
        for(int i=0;i<STAGES.length;i++) {
            if(i>0) line.append(' ');
            line.append(STAGES[i]).append('=').append(Math.round(totals[i]*1000/gpuCount)/1000.0);
        }
        return line.toString();
    }
    private void resetGpuWindow() {
        Arrays.fill(totals,0);
        gpuCount=0;
        gpuTotal=0;
    }
    double gpuMs() { return gpuMs; }
    int generation() { return generation; }
    private final long[] durations = new long[8192];

    void resetWindow() { first=previous=firstPresented=0; count=0; generation++; resetGpuWindow(); }

    Snapshot sample(long nanos,boolean playing,long presented) {
        if (!playing) { resetWindow(); return null; }
        if (previous==0) { previous=first=nanos; firstPresented=presented; return null; }
        long dt=nanos-previous;
        previous=nanos;
        if (dt<=0) return null;
        durations[count++]=dt;
        if (nanos-first<5_000_000_000L && count<durations.length) return null;
        Arrays.sort(durations,0,count);
        var snapshot=new Snapshot(count,count*1e9/(nanos-first),
                durations[(int)Math.ceil(.99*count)-1]*1e-6,(presented-firstPresented)*1e9/(nanos-first),
                gpuCount==0 ? 0 : gpuTotal/gpuCount,stages());
        resetGpuWindow();
        firstPresented=presented;
        first=nanos;
        count=0;
        return snapshot;
    }
}
