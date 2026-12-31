package dev.voxlumen;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.phys.Vec3;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;

/**
 * The ray scene only contains uploaded meshes. A missing nonempty section is
 * different from an empty section, particularly above an underground camera.
 * Capture that distinction on the extraction thread, before frustum culling.
 */
public final class SkyOcclusion {
    public interface Source { ChunkSkyLightSources vl$skySources(); }
    static final int RADIUS=10, SIDE=2*RADIUS+1, AREA=SIDE*SIDE;
    static final int INDEX=Frame.EFFECTS+60, BYTES=16*(1+AREA);
    final int[] solid=new int[AREA], lowest=new int[AREA], highest=new int[AREA];
    int x,y,z,eyeSky;
    private WeakReference<ClientLevel> world=new WeakReference<>(null);
    private long tick;
    private float eyeX,eyeY,eyeZ;
    boolean active;

    boolean locate(Vec3 eye) {
        var pos=BlockPos.containing(eye);
        int ox=(pos.getX()>>4)-RADIUS,oy=(pos.getY()>>4)-RADIUS,oz=(pos.getZ()>>4)-RADIUS;
        boolean changed=x!=ox || y!=oy || z!=oz;
        eyeX=(float)(eye.x-ox*16);eyeY=(float)(eye.y-oy*16);eyeZ=(float)(eye.z-oz*16);
        x=ox;y=oy;z=oz;
        return changed;
    }

    void capture(ClientLevel level,Vec3 eye) {
        active=false;
        // A camera inside a waterfall can look straight into the same cave
        // through a thin water sheet. Crossing its surface does not remove
        // the roof or make a truncated indirect path a sky sample.
        if(!level.dimensionType().hasSkyLight())return;
        eyeSky=level.getBrightness(LightLayer.SKY,BlockPos.containing(eye));
        if(eyeSky>3)return;
        if(locate(eye) || !world.refersTo(level) || tick!=level.getGameTime()) {
            if(!world.refersTo(level))world=new WeakReference<>(level);
            tick=level.getGameTime();
            var source=level.getChunkSource();
            for(int i=0;i<AREA;i++) {
                var chunk=source.getChunkNow(x+i%SIDE,z+i/SIDE);
                if(chunk==null) {
                    solid[i]=-1;
                    lowest[i]=highest[i]=Integer.MAX_VALUE;
                    continue;
                }
                var sections=chunk.getSections();
                int bits=0;
                for(int j=0,k=(chunk.getMinY()>>4)-y;j<sections.length;j++,k++)
                    if(k>=0 && k<32 && !sections[j].hasOnlyAir())bits|=1<<k;
                solid[i]=bits;
                var sky=chunk.getSkyLightSources();
                if(sky==null)sky=((Source)chunk).vl$skySources();
                int bottom=Integer.MAX_VALUE,top=Integer.MIN_VALUE;
                for(int k=0;k<256;k++) {
                    int h=sky.getLowestSourceY(k&15,k>>4);
                    bottom=Math.min(bottom,h);
                    top=Math.max(top,h);
                }
                lowest[i]=bottom;
                highest[i]=top;
            }
        }
        active=true;
    }

    // Scheduling hint only. Keep shallow water, shafts and missing chunks on
    // the general shader. The sheltered shader checks each actual ray again.
    boolean deepCover() {
        if(!active || eyeSky!=0)return false;
        int floor=(y+RADIUS+3)*16;
        for(int dz=-2;dz<=2;dz++)for(int dx=-2;dx<=2;dx++) {
            int source=lowest[AREA/2+dz*SIDE+dx];
            if(source==Integer.MAX_VALUE || source<floor)return false;
        }
        return true;
    }

    void mark(int[] ready,int bx,int by,int bz) {
        int dx=(bx>>4)-x,dy=(by>>4)-y,dz=(bz>>4)-z;
        if(dx>=0 && dx<SIDE && dz>=0 && dz<SIDE && dy>=0 && dy<32)ready[dz*SIDE+dx]|=1<<dy;
    }

    void append(ByteBuffer out,int[] ready) {
        // A zero index is reserved for the unguarded outdoor fast path.
        out.putFloat(INDEX,1+(out.position()-Frame.HEADER)/16);
        out.putFloat(eyeX).putFloat(eyeY).putFloat(eyeZ).putFloat(SIDE);
        for(int i=0;i<AREA;i++)
            out.putInt(solid[i]&~ready[i]).putFloat((float)lowest[i]-16*y)
                    .putFloat((float)highest[i]-16*y).putInt(0);
    }
}
