package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.BitSet;
import java.util.List;
import static dev.voxlumen.Geometry.*;

final class TorchCoverageChecks {
    private static final int FLAGS=WICK|SOUL|(10<<EMISSION)|(0xabc<<12);
    private static final List<FireVolume> TORCHES=List.of(new FireVolume(0,0,0,.112f,.18f,.112f,FLAGS));

    private static View view(float jx,float jy) {
        // A 768 px focal length gives the 1/8-block shaft a width of 96/depth.
        return new View(Vec3.ZERO,new Vector3f(1,0,0),new Vector3f(0,1,0),new Vector3f(0,0,-1),
                1.25f,.703125f,jx,jy,new RenderSize(1920,1080),CameraMedium.AIR,0);
    }

    private static void check(boolean ok,String why) {
        if(!ok)throw new AssertionError(why);
    }

    private static BitSet append(TorchCoverage coverage,ByteBuffer data) {
        data.clear().putInt(123).position(16);
        int count=coverage.append(data);
        check(data.position()==16+16*count && data.getInt(0)==123,"Torch record alignment");
        var pixels=new BitSet();
        for(int i=16;i<data.position();i+=16) {
            int pixel=data.getInt(i);
            check(pixel>=0 && pixel<1920*1080 && !pixels.get(pixel),"Duplicate or offscreen torch pixel");
            pixels.set(pixel);
        }
        return pixels;
    }

    static void run() {
        var coverage=new TorchCoverage();
        var data=ByteBuffer.allocate(16+TorchCoverage.MAX_BYTES).order(ByteOrder.nativeOrder());
        var view=view(0,0);
        coverage.begin(view,192);
        coverage.section(List.of(new FireVolume(3,5,7,.112f,.18f,.112f,FLAGS)),-3,-5,-151,0x1234);
        var pixels=append(coverage,data);
        int middle=540*1920+960;
        check(pixels.cardinality()==24 && pixels.get(middle-1) && pixels.get(middle) &&
                pixels.get(middle-5*1920),"Torch between pixel columns or missing lower shaft");
        check(data.getInt(20)==0x1234abc && data.getFloat(24)==144 && data.getFloat(28)==1,
                "Torch instance, cell, radial depth or weight");

        coverage.begin(view(.45f,-.4f),192);
        coverage.section(TORCHES,0,0,-144,1);
        pixels=append(coverage,data);
        check(pixels.get(middle+1920-3) && !pixels.get(middle+2),"Jitter sign or inverted Y");

        coverage.begin(view,128);
        coverage.section(TORCHES,0,0,100,0);
        coverage.section(TORCHES,0,0,-64,0);
        coverage.section(TORCHES,70,0,-120,0);
        coverage.section(List.of(new FireVolume(0,0,0,.055f,.082f,.055f,FLAGS),
                new FireVolume(0,0,0,.112f,.18f,.112f,FLAME)),0,0,-100,0);
        check(append(coverage,data).isEmpty(),"Behind eye, resolved, beyond sphere, candle or flame");
        coverage.section(TORCHES,0,0,-128.5f,1);
        check(append(coverage,data).get(middle),"Missing trace boundary margin");

        coverage.begin(view,240);
        coverage.section(TORCHES,-181,0,-144,1);
        check(append(coverage,data).isEmpty(),"Outside frustum");
        coverage.section(TORCHES,-180,0,-144,1);
        check(append(coverage,data).get(540*1920) && data.getFloat(24)>230,"Clipped edge or axial depth");

        // The table can fill up before the nearest overlapping section is visited.
        coverage.begin(view,192);
        coverage.section(TORCHES,0,0,-144,1);
        for(int y=-50;y<=50;y+=2)for(int x=-80;x<=80;x+=2)coverage.section(TORCHES,x,y,-144,2);
        coverage.section(TORCHES,0,0,-80,3);
        coverage.section(TORCHES,0,0,-120,4);
        check(append(coverage,data).cardinality()==8192 && data.position()==data.capacity(),"Torch budget");
        check(data.getInt(20)==0x3abc && data.getFloat(24)==80 && Math.abs(data.getFloat(28)-.5f)<1e-5f,
                "Nearest overlapping torch or transition weight");
    }
}
