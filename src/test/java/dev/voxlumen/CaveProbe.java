package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.world.phys.Vec3;
import static dev.voxlumen.StormProbe.wall;

/** Remove the roof from the ray scene but keep its section in the world.
 * The same clear ray should work again when a real opening is available. */
final class CaveProbe {
    private enum Shot {
        UNGUARDED, UPLOADING, UPLOADED, EMPTY, SHAFT_BLOCKED, SHAFT_OPEN,
        BOUNCE_BLOCKED, BOUNCE_OPEN, SHORT_MISS, EXIT, BLOCKED_EXIT, LAMP,
        PENDING_RIM, OPEN_RIM, INSIDE_ROCK, SPECTATOR_SKY, SPECTATOR_WALL
    }
    static final int FRAMES=Shot.values().length;
    private static int open;

    static int mesh(Frame frame,int index) {
        Shot shot=Shot.values()[index];
        var data=frame.sceneUpload.mapped;
        boolean indirect=shot==Shot.BOUNCE_BLOCKED || shot==Shot.BOUNCE_OPEN;
        boolean shaft=shot==Shot.SHAFT_BLOCKED || shot==Shot.SHAFT_OPEN;
        boolean rim=shot==Shot.PENDING_RIM || shot==Shot.OPEN_RIM;
        boolean upward=shot==Shot.INSIDE_ROCK || shot==Shot.SPECTATOR_SKY;
        boolean miss=shot==Shot.SHORT_MISS || shot==Shot.EXIT || shot==Shot.BLOCKED_EXIT || rim || upward;
        data.putFloat(108,0).putFloat(112,0).putFloat(116,indirect?1:.8f)
                .putFloat(120,indirect?0:.6f).putFloat(124,1).putFloat(140,1)
                .putInt(160,29).putInt(164,indirect?3:1).putInt(168,2|(1<<8));
        if(upward)data.putFloat(20,0).putFloat(24,1).putFloat(36,1).putFloat(40,0);
        if(shot==Shot.SPECTATOR_SKY || shot==Shot.SPECTATOR_WALL)
            data.putInt(Frame.EFFECTS,data.getInt(Frame.EFFECTS)|Frame.SPECTATOR);
        View.writeShadows(data.duplicate().order(data.order()).position(Frame.SHADOW_OFFSET),0,0);
        if(shaft)Volumetrics.write(data.duplicate().order(data.order()).position(Frame.VOLUME_OFFSET),
                new Config.Volumes(true,0,64,100,55,100,100,0,0,0,0));
        var dst=frame.dynamicUpload.mapped.clear();
        wall(dst,miss?4:-8,shaft?0xff000000:-1,0);
        if(shot!=Shot.UNGUARDED) {
            var sky=new SkyOcclusion();
            sky.locate(new Vec3(-8,8,-8));
            Arrays.fill(sky.lowest,40);
            Arrays.fill(frame.readySections,0);
            int roof=1<<(SkyOcclusion.RADIUS+1);
            if(upward || shot==Shot.SPECTATOR_WALL)Arrays.fill(sky.solid,1<<SkyOcclusion.RADIUS);
            if(shot==Shot.UPLOADING || shot==Shot.UPLOADED || shot==Shot.SHAFT_BLOCKED ||
                    shot==Shot.BOUNCE_BLOCKED || shot==Shot.LAMP)Arrays.fill(sky.solid,roof);
            if(shot==Shot.UPLOADED)Arrays.fill(frame.readySections,roof);
            if(rim) {
                Arrays.fill(sky.highest,40);
                Arrays.fill(sky.lowest,0);
                if(shot==Shot.PENDING_RIM)
                    sky.solid[(SkyOcclusion.RADIUS-2)*SkyOcclusion.SIDE+SkyOcclusion.RADIUS]=1<<SkyOcclusion.RADIUS;
            }
            if(shot==Shot.BLOCKED_EXIT || shot==Shot.EXIT) {
                for(int i=0;i<SkyOcclusion.AREA;i++) {
                    int dz=i/SkyOcclusion.SIDE-SkyOcclusion.RADIUS;
                    if(dz<=-2)sky.lowest[i]=0;
                    if(shot==Shot.BLOCKED_EXIT && dz==-1)sky.solid[i]=1<<SkyOcclusion.RADIUS;
                }
            }
            frame.skyOcclusion=sky;
        }
        if(shot==Shot.LAMP) {
            var lights=new LightSet();
            lights.add(new Geometry.Light(0,0,-6,2,1,.1f,0,0),0,0,0);
            lights.write(data);
        }
        return 1;
    }

    static void pixels(ByteBuffer rgba,int index) {
        Shot shot=Shot.values()[index];
        int r=0,g=0,b=0;
        for(int y=100;y<116;y++)for(int x=184;x<200;x++) {
            int v=rgba.getInt(4*(384*y+x));
            r+=v&255;g+=v>>>8&255;b+=v>>>16&255;
        }
        r/=256;g/=256;b/=256;
        System.out.printf("Cave %-16s | mean RGB %d %d %d%n",shot,r,g,b);
        boolean ok=switch(shot) {
            case UNGUARDED -> {open=r;yield r>100;}
            case EMPTY, UPLOADED -> Math.abs(open-r)<=1;
            case SHAFT_OPEN, BOUNCE_OPEN, EXIT, OPEN_RIM, SPECTATOR_SKY -> g>10;
            case LAMP -> r>40 && r>g && b<2;
            default -> Math.max(r,Math.max(g,b))<=1;
        };
        if(!ok)throw new AssertionError("Unexpected sky visibility in "+shot);
    }
}
