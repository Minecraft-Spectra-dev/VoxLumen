package dev.voxlumen;

import net.minecraft.client.renderer.state.level.*;
import net.minecraft.world.level.dimension.DimensionType.Skybox;
import net.minecraft.world.phys.Vec3;
import org.joml.*;
import java.lang.Math;
import java.nio.ByteBuffer;

/** World space is relative to the eye. The native blit flips Y, so row 0 is the bottom. */
record View(Vec3 eye, Vector3f right, Vector3f up, Vector3f forward, float tanX, float tanY,
            float jx,float jy,RenderSize size,CameraMedium medium,float sunAngle) {
    static float halton(int n,int base) {
        float digit=1, result=0;
        for (;n>0;n/=base) { digit/=base; result+=digit*(n%base); }
        return result;
    }
    static View of(LevelRenderState level, RenderSize size, int frame,Reconstruction mode) {
        var c=level.cameraRenderState;
        var rot=c.orientation;
        return new View(c.pos,rot.transform(new Vector3f(1,0,0)),rot.transform(new Vector3f(0,1,0)),
                rot.transform(new Vector3f(0,0,-1)),1/Math.max(.01f,Math.abs(c.projectionMatrix.m00())),
                1/Math.max(.01f,Math.abs(c.projectionMatrix.m11())),
                mode.jitter(frame,2),mode.jitter(frame,3),size,((CameraMedium.Link)c).vl$medium(),
                level.skyRenderState.sunAngle);
    }
    private static void vec(ByteBuffer out,Vector3fc v,float w) {
        out.putFloat(v.x()).putFloat(v.y()).putFloat(v.z()).putFloat(w);
    }
    static Vector3f sunDirection(float angle,int tilt) {
        float y=(float)Math.cos(angle);
        double t=Math.toRadians(tilt);
        return new Vector3f(-(float)Math.sin(angle),y*(float)Math.cos(t),y*(float)Math.sin(t));
    }
    private static float wrap(double value,double cycle) {
        return (float)(value-cycle*Math.floor(value/cycle));
    }
    static int flags(Config cfg) {
        return cfg.denoise() | (cfg.samples()<<8) | (cfg.stainedGlassTexture()?1<<16:0)
                | (cfg.grading().autoExposure().ordinal()<<Frame.EXPOSURE_SHIFT);
    }
    static void writeGrading(ByteBuffer out, Config.Grading g) {
        out.putFloat(g.toneMap().ordinal()).putFloat((float)Math.pow(2,g.exposureTenths()/10.0)-1)
           .putFloat((g.contrast()-100)*.01f).putFloat((g.saturation()-100)*.01f);
        // Normalize white balance to keep neutral luminance stable. Channel gains are independent.
        double warm=g.temperature()*.0065, tint=g.tint()*.0035;
        double r=Math.pow(2,warm+tint), green=Math.pow(2,-tint), b=Math.pow(2,-warm+tint);
        double white=.2126*r+.7152*green+.0722*b;
        out.putFloat((float)(r/white*(g.redGain()*.01)-1))
           .putFloat((float)(green/white*(g.greenGain()*.01)-1))
           .putFloat((float)(b/white*(g.blueGain()*.01)-1)).putFloat(g.vibrance()*.01f);
        double hue=Math.toRadians(g.hue());
        out.putFloat((float)(Math.cos(hue)-1)).putFloat((float)Math.sin(hue))
           .putFloat(g.shadows()*.01f).putFloat(g.highlights()*.01f);
    }
    // Preserve the old sampling footprints at 0, 33, 67 and 100 percent.
    private static float footprint(int width,float low,float medium,float high) {
        if(width<=33) return low*(width/33f);
        if(width<=67) return low+(medium-low)*((width-33)/34f);
        return medium+(high-medium)*((width-67)/33f);
    }
    static void writeShadows(ByteBuffer out,int width,int smoothing) {
        out.putFloat(footprint(width,.0046f,.012f,.026f))
           .putFloat(footprint(width,.42f,.78f,.998f))
           .putFloat(footprint(width,.035f,.08f,.15f))
           .putFloat(smoothing*.01f);
    }
    // Reduce in double precision so sub-block detail survives at the world border.
    static void writeAtmosphere(ByteBuffer out, Vec3 eye, double seconds, Config cfg, boolean sky) {
        writeGrading(out,cfg.grading());
        writeShadows(out,cfg.shadowWidth(),cfg.sunShadowSmoothing());
        // Scene fills this span after it knows which liquid surfaces are resident.
        for(int i=0;i<Frame.WATER_BYTES;i+=8)out.putLong(0);
        var cloud=cfg.clouds();
        double wind=seconds*cloud.speed()*.01;
        double frequency=cloud.noiseDensity()/42000.0;
        out.putFloat(wrap((eye.x-11*wind)*frequency,64)).putFloat(wrap((eye.z-5*wind)*frequency,64))
           .putFloat((float)eye.y).putFloat(cloud.shadows()*.01f);
        out.putFloat(cloud.height()).putFloat(cloud.thickness()).putFloat(cloud.coverage()*.01f)
           .putFloat(cloud.density()*.01f);
        boolean active=sky && cloud.enabled() && cloud.density()>0 && cloud.coverage()>0;
        out.putFloat((float)frequency).putFloat(cloud.detail())
           .putFloat(active ? 320+192*cloud.quality() : 0).putFloat(10+6*cloud.quality());
    }
    boolean underWater() { return medium==CameraMedium.WATER; }
    boolean accepts(View previous) {
        // A time jump changes indirect skylight even when an icy wall stays in
        // exactly the same place. Normal day/night drift and angle wrap are safe.
        return previous!=null && size.equals(previous.size) && medium==previous.medium &&
                eye.distanceToSqr(previous.eye)<64 && forward.dot(previous.forward)>.7f &&
                Math.cos(sunAngle-previous.sunAngle)>.99;
    }
    boolean write(ByteBuffer out,View previous,LevelRenderState state,int w,int h,int frame,
               Config cfg,boolean showOutline,boolean dlss) {
        boolean accept=accepts(previous);
        View old=accept ? previous : this;
        float far=Math.max(32,Math.min(cfg.radius()*16,state.cameraRenderState.fogData.renderDistanceEnd));
        vec(out,right,tanX); vec(out,up,tanY); vec(out,forward,far);
        vec(out,old.right,old.tanX); vec(out,old.up,old.tanY);
        vec(out,old.forward,dlss ? 1:0);
        out.putFloat((float)(eye.x-old.eye.x)).putFloat((float)(eye.y-old.eye.y))
           .putFloat((float)(eye.z-old.eye.z)).putFloat(accept ? 1:0);
        var sky=state.skyRenderState;
        boolean sun=sky.skybox!=Skybox.NONE && sky.skybox!=Skybox.END && sky.skyColor!=null;
        vec(out,sunDirection(sky.sunAngle,cfg.celestialTilt()),sun ? Math.clamp(sky.rainBrightness,0,1):0);
        if (sun) vec(out,sky.skyColor,1);
        else if (sky.skybox==Skybox.END) vec(out,new Vector3f(.18f,.12f,.25f),0);
        else vec(out,new Vector3f(state.cameraRenderState.fogData.color.x,state.cameraRenderState.fogData.color.y,
                state.cameraRenderState.fogData.color.z),0);
        out.putInt(size.width()).putInt(size.height()).putInt(w).putInt(h);
        out.putInt(frame).putInt(cfg.bounces()).putInt(flags(cfg)).putInt(medium.ordinal());
        out.putFloat(jx).putFloat(jy).putFloat(old.jx).putFloat(old.jy);
        if (showOutline && state.blockOutlineRenderState!=null) {
            var pos=state.blockOutlineRenderState.pos();
            out.putFloat((float)(pos.getX()-eye.x)).putFloat((float)(pos.getY()-eye.y))
               .putFloat((float)(pos.getZ()-eye.z)).putFloat(1);
        } else out.putLong(0).putLong(0);
        writeAtmosphere(out,eye,(state.gameTime+ (double)state.worldPartialTicks)/20,cfg,sun);
        out.putLong(0).putLong(0); // hand ranges, dense lighting flag and emitter count
        if (out.position()!=Frame.VIEW_BYTES) throw new IllegalStateException("Wrong GPU view layout");
        ((Weather.Link)state.cameraRenderState).vl$weather().write(out,state.weatherRenderState,eye,
                state.gameTime,state.worldPartialTicks,sun);
        return !accept;
    }
    // Bounds apply only to the first ray. Glass can bend subsequent rays outside the box.
    void writeHandRange(ByteBuffer out,ByteBuffer vertices,int worldQuads) {
        int start=worldQuads*Geometry.QUAD;
        if(start==vertices.position()) {
            out.putLong(Frame.VIEW_BYTES-16,0);
            return;
        }
        float x0=1,y0=1,x1=-1,y1=-1;
        for(int i=start;i<vertices.position();i+=Geometry.STRIDE) {
            float x=vertices.getFloat(i),y=vertices.getFloat(i+4),z=vertices.getFloat(i+8);
            float depth=forward.dot(x,y,z);
            float u=right.dot(x,y,z)/(tanX*depth),v=up.dot(x,y,z)/(tanY*depth);
            if(!(depth>.0001f) || !Float.isFinite(u) || !Float.isFinite(v)) {
                // Primitives crossing the eye plane can reach any part of the viewport.
                x0=y0=-1;
                x1=y1=1;
                break;
            }
            x0=Math.min(x0,u); x1=Math.max(x1,u);
            y0=Math.min(y0,v); y1=Math.max(y1,v);
        }
        out.putInt(Frame.VIEW_BYTES-16,range(x0,x1,size.width()));
        out.putInt(Frame.VIEW_BYTES-12,range(y0,y1,size.height()));
    }
    private static int range(float low,float high,int size) {
        // Half-open pixel interval with a two-pixel guard for jitter and rounding.
        int min=(int)Math.max(0,(low+1)*(.5f*size)-2);
        int max=(int)Math.min(size,(high+1)*(.5f*size)+3);
        return min | (max<<16);
    }
}
