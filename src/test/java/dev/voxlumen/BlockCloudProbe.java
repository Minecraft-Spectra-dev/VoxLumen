package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Properties;
import net.minecraft.world.phys.Vec3;
import static dev.voxlumen.AtmosphereProbe.H;
import static dev.voxlumen.AtmosphereProbe.W;

/** Compare the same sky with a clear reference, at both cloud-map resolutions. */
final class BlockCloudProbe {
    private enum Shot { CLEAR, DAY, LOW, DENSE, WIND, ABOVE, NIGHT, VOLUME, OFF }
    static final int FRAMES = Shot.values().length;
    private static int[] clear, day;
    private static int covered;

    static int mesh(Frame frame, int index) {
        Shot shot = Shot.values()[index];
        var p = new Properties();
        p.setProperty("volumetricLighting", "false");
        p.setProperty("autoExposure", "OFF");
        p.setProperty("toneMap", "ACES");
        p.setProperty("cartoonClouds", Boolean.toString(shot != Shot.VOLUME));
        if (shot == Shot.CLEAR) p.setProperty("cloudCoverage", "0");
        if (shot == Shot.OFF) p.setProperty("volumetricClouds", "false");
        if (shot == Shot.DENSE) p.setProperty("cloudCoverage", "100");
        if (shot == Shot.LOW) p.setProperty("cloudQuality", "0");
        var cfg = Config.parse(p);
        var scene = frame.sceneUpload.mapped;
        scene.putFloat(108,0).putInt(Frame.PATH_DEPTH_OFFSET,1).putInt(Frame.FLAGS_OFFSET, View.flags(cfg));
        scene.putLong(176,0).putLong(184,0);
        float pitch = shot == Shot.ABOVE ? -.55f : .31f;
        float s = (float)Math.sin(pitch), c = (float)Math.cos(pitch);
        float u = .6f, v = .8f;
        scene.putFloat(0,v).putFloat(8,u).putFloat(12,.9f)
             .putFloat(16,-s*u).putFloat(20,c).putFloat(24,s*v).putFloat(28,.50625f)
             .putFloat(32,c*u).putFloat(36,s).putFloat(40,-c*v);
        scene.putFloat(112,.6f).putFloat(116,shot == Shot.NIGHT ? -.8f : .8f).putFloat(120,0);
        scene.position(13*16);
        View.writeAtmosphere(scene,new Vec3(0,shot == Shot.ABOVE ? 3650 : 70,0),shot == Shot.WIND ? 105 : 3,cfg,true);
        scene.position(Frame.HEADER);
        var dst = frame.dynamicUpload.mapped.clear();
        for(int i=0;i<4;i++) dst.putFloat(i==0||i==3?-1:1).putFloat(i<2?-1:1).putFloat(3)
                .putFloat(0).putFloat(0).putInt(-1).putInt(0);
        return 1;
    }

    private static int changed(int[] a, int[] b) {
        int count = 0;
        for (int i=0;i<a.length;i++) if (Math.abs((a[i]&255)-(b[i]&255))>10) count++;
        return count;
    }

    static void pixels(ByteBuffer src, int index) {
        Shot shot = Shot.values()[index];
        int[] data = new int[W*H];
        src.asIntBuffer().get(data);
        AtmosphereProbe.save("blocks-"+shot,data);
        if(shot == Shot.CLEAR) { clear = data; return; }
        int visible = changed(data,clear);
        int difference = day == null ? 0 : changed(data,day);
        long sum = 0;
        for(int pixel:data) sum += pixel&255;
        System.out.printf("Block clouds %s | clear delta %d day delta %d mean red %d%n",shot,visible,difference,sum/data.length);
        boolean valid = switch(shot) {
            case DAY -> {
                day = data;
                covered = visible;
                yield visible > W*H/40 && visible < W*H/2;
            }
            case LOW -> visible > covered*.6 && difference < covered*.5;
            case DENSE -> visible > covered*1.15;
            case WIND, VOLUME -> difference > covered/2;
            case ABOVE -> sum > 5L*data.length && difference > covered/2;
            case NIGHT -> sum < 55L*data.length;
            case OFF -> visible == 0;
            default -> false;
        };
        if(!valid) throw new AssertionError("Unexpected block cloud coverage or lighting in "+shot);
    }
}
