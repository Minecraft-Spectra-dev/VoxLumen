package dev.voxlumen;

import java.util.Locale;

/** UI order is independent of the NGX PerfQuality enum. Only a user action changes the mode. */
public enum Reconstruction {
    NATIVE(-1,1,1,"Native"), DLAA(5,1,8,"DLAA"), QUALITY(2,2.0/3,18,"DLSS Quality"),
    BALANCED(1,.58,24,"DLSS Balanced"), PERFORMANCE(0,.5,32,"DLSS Performance"),
    ULTRA_PERFORMANCE(3,1.0/3,72,"DLSS Ultra Performance");
    final int ngx, phases;
    final double ratio;
    final String label;
    Reconstruction(int ngx,double ratio,int phases,String label) {
        this.ngx=ngx; this.ratio=ratio; this.phases=phases; this.label=label;
    }
    String key() { return "voxlumen.mode."+name().toLowerCase(Locale.ROOT); }
    static Reconstruction parse(String s) {
        if(s!=null) try { return valueOf(s.strip().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException ignored) {}
        return QUALITY;
    }
    RenderSize estimate(int w,int h) {
        if (w<=0 || h<=0) throw new IllegalArgumentException("Empty output");
        return new RenderSize(Math.max(1,(int)Math.round(w*ratio)),Math.max(1,(int)Math.round(h*ratio)));
    }
    float jitter(int frame,int base) {
        return this==NATIVE ? 0f : View.halton(Math.floorMod(frame,phases)+1,base)-.5f;
    }
}
