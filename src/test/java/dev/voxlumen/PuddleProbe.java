package dev.voxlumen;

import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Properties;
import static dev.voxlumen.StormProbe.*;

/** The camera has no nearby rain particles. A road eight blocks below it
 * crosses the origin, shelter, a dry biome and several chunk boundaries. */
final class PuddleProbe {
    private enum Shot { OFF, EXTENDED, SHORT, PARTIAL, NO_RAIN, DISABLED }
    static final int FRAMES=Shot.values().length;
    private static final Vec3 EYE=new Vec3(-17.75,-12,15.625);
    private static int[] dry;
    private static ByteBuffer dryGuides;

    static int mesh(Frame frame,int f) {
        Shot shot=Shot.values()[f];
        var props=new Properties();
        props.setProperty("volumetricClouds","false");
        var view=frame.sceneUpload.mapped;
        view.putFloat(44,144).putFloat(96,0).putFloat(108,0).putFloat(124,0)
                .putInt(164,1).putInt(168,1<<8).putLong(176,0).putLong(184,0);
        view.position(13*16);
        View.writeAtmosphere(view,EYE,3,Config.parse(props),true);
        var weather=new WeatherRenderState();
        weather.intensity=shot==Shot.NO_RAIN?0:1;
        weather.radius=3;
        Weather.writeColumns(view,weather,EYE,60,0,0,true);
        view.position(Frame.HEADER);
        if(shot!=Shot.OFF && shot!=Shot.DISABLED) {
            var map=frame.puddles=new PuddleMap.Snapshot();
            int r=map.radius=shot==Shot.SHORT?2:8,side=2*r+1;
            for(int z=-r;z<=r;z++)for(int x=-r;x<=r;x++) {
                short[] tile=map.tiles[(z+r)*side+x+r]=new short[256];
                Arrays.fill(tile,(short)-20);
                if(shot==Shot.PARTIAL)for(int i=0;i<256;i++) {
                    int worldX=-32+16*x+(i&15);
                    if(worldX< -32)tile[i]=-16; // roof above the road
                    if(worldX>=0)tile[i]=PuddleMap.DRY;
                }
            }
        }
        var b=frame.dynamicUpload.mapped.clear();
        quad(b,0xffababab,0,-180,-8,0,180,-8,0,180,-8,-160,-180,-8,-160);
        for(int i=-5;i<=5;i++) {
            int x=10*i;
            quad(b,0xff4884ff,9<<8,x-1,-8,-109,x+1,-8,-109,x+1,11,-109,x-1,11,-109);
        }
        return b.position()/Geometry.QUAD;
    }
    private static int changed(int[] a,int[] b,int x0,int x1,int y0,int y1) {
        int n=0;
        for(int y=y0;y<y1;y++)for(int x=x0;x<x1;x++) {
            int i=y*W+x;
            if(Math.abs((a[i]&255)-(b[i]&255))>16)n++;
        }
        return n;
    }
    private static void check(boolean ok,String msg) { if(!ok)throw new AssertionError(msg); }
    static void pixels(ByteBuffer src,ByteBuffer guides,int f,Reconstruction mode) {
        var shot=Shot.values()[f];
        var data=new int[W*H];
        src.asIntBuffer().get(data);
        save(shot,data,mode);
        if(shot==Shot.OFF) {
            dry=data;
            dryGuides=ByteBuffer.allocate(guides.capacity()).put(guides.duplicate()).flip();
        }
        // At this projection the middle strip from row 270 to 309 sees
        // 48..85 blocks of forward depth, safely beyond a two-chunk limit.
        int near=changed(data,dry,500,780,30,160);
        int far=changed(data,dry,555,725,270,310);
        int left=changed(data,dry,220,405,270,310);
        int right=changed(data,dry,890,1060,270,310);
        System.out.printf("Puddles %s | near %d far %d roof %d dry biome %d%n",shot,near,far,left,right);
        switch(shot) {
            case EXTENDED -> check(far>1800 && left>1700 && right>1700,"Puddles tied to airborne weather radius");
            case SHORT -> check(far==0 && near>3500,"Puddle distance control");
            case PARTIAL -> check(far>1800 && left==0 && right==0,"Roof, negative Y or dry biome");
            case NO_RAIN,DISABLED -> {
                // Compare every HDR component before DLSS can vary the outermost pixels.
                check(dryGuides.mismatch(guides)==-1,"Stale wet ground in lighting or material response");
                check(near+far+left+right==0,"Puddle history remained visible after disabling");
            }
        }
    }
}
