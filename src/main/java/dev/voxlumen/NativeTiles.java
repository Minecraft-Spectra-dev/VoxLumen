package dev.voxlumen;

import java.nio.ByteBuffer;

/** Routes complex primary rays and tracks the native, unjittered radiance cache. */
final class NativeTiles {
    static final int TRACK=1<<11, REUSE=1<<12, SEED=1<<13, AIR_PRIMARY=1<<20, SHORE=1<<21;
    private static final int OLD_UPSCALING=92, EYE=96, VALID=108, DIMENSIONS=Frame.DIMENSIONS;
    private static final int MEDIUM=Frame.MEDIUM_OFFSET;
    private static final int CLOUD=Frame.VIEW_BYTES-64, WEATHER=Frame.WEATHER_OFFSET;
    private final int[] last=new int[Weather.WATER_CLOCK/4];
    private int age, revision, renderFlags, scatter, puddleRadius, lightGrid;
    private float sunX, sunY, sunZ, windX, windZ, highX, highZ, fogX, fogZ, phase;
    private int skyPeriod=8;

    static long metadataBytes(int w,int h) {
        // Two dispatch headers. SR uses the inactive native tile state as
        // its water work list. The normal list keeps lens history in zw.
        return 32L + 32L*Math.ceilDiv(w,8)*Math.ceilDiv(h,8);
    }

    void reset() { age=0; revision++; }
    int revision() { return revision; }
    int skyPeriod() { return skyPeriod; }

    private static float drift(float a,float b,float period) {
        float d=Math.abs(a-b);
        return Math.min(d,period-d);
    }

    private static float displacement(float x,float z,float oldX,float oldZ,float period) {
        float dx=drift(x,oldX,period), dz=drift(z,oldZ,period);
        return (float)Math.sqrt(dx*dx+dz*dz);
    }

    private static float distance(float y,float base,float thickness) {
        return Math.max(Math.abs(base+.5f*thickness-y),.25f*thickness);
    }

    private static boolean clearAir(ByteBuffer view, boolean sr) {
        // Outdoors the spectator cutaway and the regular sky test agree.
        // Preserve the native cache's original eligibility rules.
        int effects=view.getInt(Frame.EFFECTS);
        if (view.getInt(MEDIUM)!=CameraMedium.AIR.ordinal()
                || view.getFloat(Frame.SKY_OFFSET+12)<.5f || view.getFloat(Frame.ORBIT+12)!=0
                || ((effects&Frame.SPECTATOR)!=0 && (!sr || view.getFloat(SkyOcclusion.INDEX)!=0))
                || (!sr && (view.getFloat(Frame.VIEW_BYTES-4)>=8 || view.getInt(Frame.VIEW_BYTES-8)!=0)
                    && !nativeShore(view))
                || view.getFloat(Frame.SHADOW_OFFSET+12)<=0) return false;
        // Wet RR shores apply the same column mist as trace. Retry only
        // the pixels that could need a rain film on an exposed surface.
        if (view.getFloat(Frame.WEATHER_OFFSET+12)!=0 || view.getInt(PuddleMap.META)!=0) {
            if (!sr || (effects&DistantTerrain.ENABLED)!=0 ||
                    (view.getInt(Frame.WATER_OFFSET)&(WaterPass.LOCAL|WaterPass.WIND|WaterPass.WAKES))==0 ||
                    !Kernels.diffuseRr(view,view.getInt(Frame.FLAGS_OFFSET))) return false;
        }
        if(view.getFloat(Frame.VIEW_BYTES-24)==0)return true;
        // Include the displacement allowed by waveHit at the far end.
        float altitude=view.getFloat(Frame.VIEW_BYTES-56), far=view.getFloat(44)+1;
        float bottom=view.getFloat(Frame.VIEW_BYTES-48);
        // The SR queue may also hit terrain beyond the vanilla sphere.
        if(sr)return Math.max(384,altitude+far+28)<bottom;
        float top=view.getFloat(Frame.HIGH_CLOUD+12)>0
                ? view.getFloat(Frame.HIGH_CLOUD+16)+view.getFloat(Frame.HIGH_CLOUD+20)
                : bottom+view.getFloat(Frame.VIEW_BYTES-44);
        return altitude+far<bottom || altitude-far>top;
    }

    private static boolean nativeShore(ByteBuffer view) {
        // Shore shades the reflected light directly. The refracted receiver
        // continues through indirect just like the full optical path.
        return (view.getInt(Frame.WATER_OFFSET)&(WaterPass.LOCAL|WaterPass.BOATS))==WaterPass.LOCAL;
    }

    private static int primary(ByteBuffer view,int flags,boolean sr) {
        if((flags&SEED)!=0 || !clearAir(view,sr))return flags;
        // At rest the native refresh pass already queues visible water.
        if((flags&REUSE)==0)flags|=AIR_PRIMARY;
        int water=view.getInt(Frame.WATER_OFFSET);
        // A distant ocean still has a wave field when the 32x32 grid under
        // the camera contains no water. Only native tile reuse needs that grid.
        if(sr ? (water&(WaterPass.LOCAL|WaterPass.WIND|WaterPass.WAKES))!=0
                : nativeShore(view))
            flags|=SHORE;
        return flags;
    }

    void plan(ByteBuffer view,int maxStorage) {
        int flags=view.getInt(Frame.FLAGS_OFFSET)&~(TRACK|REUSE|SEED|AIR_PRIMARY|SHORE);
        // Accumulation and spatial GI need fresh paths at every pixel.
        // Keep the revision set by Scene on mesh addition, eviction or replacement.
        if ((view.getInt(Frame.EFFECTS)&Frame.PROGRESSIVE)!=0 || IndirectReservoirs.requested(view)) {
            age=0;
            view.putInt(Frame.FLAGS_OFFSET,flags);
            return;
        }
        int w=view.getInt(DIMENSIONS),h=view.getInt(DIMENSIONS+4);
        boolean sr=view.getFloat(OLD_UPSCALING)!=0;
        boolean rr=(flags&View.RR_MODE_BIT)!=0;
        // Indirect dispatch emits batches of 32 within the guaranteed X limit.
        if((view.getInt(Frame.EFFECTS)&Frame.NO_ADAPTIVE)!=0 || w<=0 || h<=0 ||
                (long)Math.ceilDiv(w,8)*Math.ceilDiv(h,8)>65535L*32 ||
                (flags&255)!=2 || view.getInt(Frame.PATH_DEPTH_OFFSET)<2 ||
                (rr && !sr) || view.getInt(Lightning.COUNT)!=0 ||
                16L*w*h+16+metadataBytes(w,h)>maxStorage) {
            reset();
            view.putInt(Frame.FLAGS_OFFSET,flags);
            return;
        }
        if(view.getInt(MEDIUM)==CameraMedium.WATER.ordinal()) {
            reset();
            // No temporal tile reuse underwater. The primary pass can still
            // resolve ordinary submerged receivers and queue optical rays.
            if(view.getFloat(VALID)>0 && view.getFloat(Frame.ORBIT+12)==0 &&
                    (sr || (w==view.getInt(DIMENSIONS+8) && h==view.getInt(DIMENSIONS+12))) &&
                    Kernels.submergedPrimary(view,flags))flags|=AIR_PRIMARY;
            view.putInt(Frame.FLAGS_OFFSET,flags);
            return;
        }
        if(sr || w!=view.getInt(DIMENSIONS+8) || h!=view.getInt(DIMENSIONS+12)) {
            // Both SR and RR retrace the entire input grid. In particular RR
            // uses the previous history as scratch and must never reuse tiles.
            reset();
            // Normal worlds and ray-traced distant terrain can use the same
            // split. A raster-only provider still needs the full composite.
            int terrain=view.getInt(Frame.EFFECTS)&(DistantTerrain.ENABLED|DistantTerrain.RAY_MESH);
            if(sr && terrain!=DistantTerrain.ENABLED)flags=primary(view,flags,true);
            view.putInt(Frame.FLAGS_OFFSET,flags);
            return;
        }
        boolean same=view.getFloat(VALID)>0 && view.getFloat(EYE)==0 && view.getFloat(EYE+4)==0 && view.getFloat(EYE+8)==0;
        // Compare all camera, display and lighting settings, including the volume
        // grid base. Its checkerboard is valid only if the same grid was seeded.
        // Skip both wind phases, cloud-deck coordinates and the orbital clock.
        // Only their motion, not the clock itself, affects the sky cadence.
        same &= unchanged(view,0,48) & unchanged(view,Frame.SUN_OFFSET+12,DIMENSIONS+16)
                & unchanged(view,Frame.PATH_DEPTH_OFFSET,Frame.FLAGS_OFFSET)
                & unchanged(view,MEDIUM,Frame.WATER_OFFSET)
                & unchanged(view,Frame.WATER_OFFSET+Frame.WATER_BYTES,Frame.HIGH_CLOUD)
                & unchanged(view,Frame.HIGH_CLOUD+8,Frame.FOG)
                & unchanged(view,Frame.FOG+8,Frame.ORBIT)
                & unchanged(view,Frame.ORBIT+12,CLOUD)
                & unchanged(view,CLOUD+8,Frame.VIEW_BYTES-16);
        int lightEnd=Frame.VIEW_BYTES+32*(int)view.getFloat(Frame.VIEW_BYTES-4);
        int nextGrid=view.getInt(Frame.LIGHT_GRID+12);
        same &= lightGrid==nextGrid;
        lightGrid=nextGrid;
        same &= unchanged(view,Frame.VIEW_BYTES-8,lightEnd) & unchanged(view,WEATHER,WEATHER+8);
        boolean wet=view.getFloat(WEATHER+12)>0;
        same &= unchanged(view,WEATHER+12,wet?Weather.WATER_CLOCK:WEATHER+16);
        int water=view.getInt(Frame.WATER_OFFSET)&(WaterPass.SUN|WaterPass.LOCAL|WaterPass.SCATTER);
        int puddles=wet?view.getInt(PuddleMap.META):0;
        int settings=flags&((1<<20)-1);
        same &= settings==renderFlags && water==scatter && puddles==puddleRadius;
        renderFlags=settings; scatter=water; puddleRadius=puddles;
        // Estimate displacement in pixels for each active sky layer. Crossing
        // a wrapped noise or orbit seam is not a camera cut.
        float u=view.getFloat(CLOUD),v=view.getFloat(CLOUD+4);
        float highU=view.getFloat(Frame.HIGH_CLOUD), highV=view.getFloat(Frame.HIGH_CLOUD+4);
        float orbit=view.getFloat(Frame.ORBIT+8);
        skyPeriod=8;
        if(age>0) {
            float projection=h/Math.max(.0001f,2*view.getFloat(28));
            float pixels=0;
            if(view.getFloat(CLOUD+40)>0) {
                float y=view.getFloat(CLOUD+8);
                float shift=displacement(u,v,windX,windZ,256);
                float depth=distance(y,view.getFloat(CLOUD+16),view.getFloat(CLOUD+20));
                pixels=projection*shift/Math.max(.0001f,depth*view.getFloat(CLOUD+32));
                same &= shift<.25f;
                if(view.getFloat(Frame.HIGH_CLOUD+12)>0) {
                    float high=displacement(highU,highV,highX,highZ,64);
                    float upper=distance(y,view.getFloat(Frame.HIGH_CLOUD+16),view.getFloat(Frame.HIGH_CLOUD+20));
                    pixels=Math.max(pixels,projection*high*1800/Math.max(1,upper));
                    same &= high<.25f;
                }
            }
            if(view.getFloat(Frame.ORBIT+12)!=0) {
                float turn=drift(orbit,phase,1);
                pixels=Math.max(pixels,projection*turn*16);
                same &= turn<.005f;
            }
            if(view.getInt(Frame.FOG_GRID)>0) {
                float shift=displacement(view.getFloat(Frame.FOG),view.getFloat(Frame.FOG+4),fogX,fogZ,256);
                float depth=distance(view.getFloat(CLOUD+8),view.getFloat(Frame.FOG+16),view.getFloat(Frame.FOG+20));
                pixels=Math.max(pixels,projection*shift/Math.max(.0001f,depth*view.getFloat(Frame.FOG+8)));
                same &= shift<.25f;
            }
            skyPeriod=pixels>.55f?1:pixels>.2f?2:pixels>.08f?4:8;
        }
        fogX=view.getFloat(Frame.FOG);
        fogZ=view.getFloat(Frame.FOG+4);
        windX=u; windZ=v; highX=highU; highZ=highV; phase=orbit;
        float x=view.getFloat(Frame.SUN_OFFSET),y=view.getFloat(Frame.SUN_OFFSET+4),z=view.getFloat(Frame.SUN_OFFSET+8);
        if(!same || Math.abs(x-sunX)>.002f || Math.abs(y-sunY)>.002f || Math.abs(z-sunZ)>.002f ||
                (y>=0)!=(sunY>=0)) reset();
        if(age==0) { sunX=x; sunY=y; sunZ=z; }
        if(age>=3)flags|=REUSE;
        else if(age==2)flags|=SEED;
        if(age<3)age++;
        view.putInt(Frame.FLAGS_OFFSET,primary(view,flags,false)|TRACK);
    }

    private boolean unchanged(ByteBuffer view,int from,int end) {
        boolean same=true;
        for(int offset=from;offset<end;offset+=4) {
            int value=view.getInt(offset);
            same &= value==last[offset/4];
            last[offset/4]=value;
        }
        return same;
    }
}
