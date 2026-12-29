package dev.voxlumen;

import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.nio.ByteBuffer;
import java.util.List;
import static dev.voxlumen.WaterPass.*;
import static org.lwjgl.vulkan.VK12.*;

/** Read back the shipped wave, caustic and scattering buffers. Runs only with gpuCase=water. */
final class WaterProbe implements AutoCloseable {
    static final int ICE_FIRST=32, WALL_FIRST=ICE_FIRST+3, BODY_FIRST=WALL_FIRST+3;
    static final int BOAT_FIRST=BODY_FIRST+10, RAFT_FIRST=BOAT_FIRST+3;
    private static final int FAR_FIRST=RAFT_FIRST+2;
    static final int FRAMES=FAR_FIRST+3;
    private static final int CELL_COUNT=GRID*GRID;
    final WaterPass pass;
    private final Gpu.Buffer fields,lights;
    private final int width,height;
    Vec3 eye;
    private int side;
    private WaterContacts.Snapshot batch;
    private boolean day;
    private int[] frozen;
    private int[] stationary;
    private int[] iceReference;
    private float proxyHeight,wakeSlope,syncHeight,syncSlope;
    private int wetCenter,wetSide;
    private int[] calm;
    WaterProbe(Gpu gpu,int w,int h){
        pass=new WaterPass(gpu);
        width=w;height=h;
        fields=gpu.upload(PATH_OFFSET,VK_BUFFER_USAGE_TRANSFER_DST_BIT);
        lights=gpu.upload(16*((w+3)/4)*((h+3)/4),VK_BUFFER_USAGE_TRANSFER_DST_BIT);
    }
    private static void plane(ByteBuffer out,float x0,float x1,float y,float z0,float z1,int flags) {
        for(int i=0;i<4;i++) out.putFloat(i>=2?x1:x0).putFloat(y).putFloat(i==1||i==2?z1:z0)
            .putFloat(0).putFloat(0).putInt(-1).putInt(flags);
    }
    int prepare(Frame frame,RenderSize size,int index){
        var scene=frame.sceneUpload.mapped;
        Volumetrics.write(scene.position(Frame.VOLUME_OFFSET),Config.parse(ProbeSettings.baseline()).volumes());
        scene.position(Frame.HEADER);
        if(index>=FAR_FIRST)return farWake(frame,size,index-FAR_FIRST);
        if(index>=RAFT_FIRST)return raftEdge(frame,size,index-RAFT_FIRST);
        if(index>=BOAT_FIRST)return boat(frame,size,index-BOAT_FIRST);
        if(index>=BODY_FIRST)return body(frame,size,index-BODY_FIRST);
        if(index>=WALL_FIRST)return submergedWall(frame,size,index-WALL_FIRST);
        if(index>=ICE_FIRST)return iceSheet(frame,index-ICE_FIRST);
        boolean wall=index<11;
        boolean underwater=index<20 || index>=26;
        // A wave starts before dawn. The first daylight frame grows the path
        // buffer; the same pulse must still be measurable at index 10.
        day=index>=2 && index!=21;
        eye=new Vec3(index<6?-2.15:-.65,underwater?-1.6:1.25,3.5);
        var b=frame.dynamicUpload.mapped.clear();
        plane(b,-32,32,-4,-32,32,0);
        for(int i=-6;i<6;i++)plane(b,2*i,2*i+.88f,2,-12,2,0);
        plane(b,-32,32,0,-32,32,Geometry.WATER|Geometry.GLASS);
        int quads=b.position()/Geometry.QUAD;
        ByteBuffer data=frame.sceneUpload.mapped;
        data.putFloat(112,.28f).putFloat(116,day?.96f:-.96f).putFloat(120,0).putInt(172,underwater?1:0);
        if(index==11)pass.map.invalidate();
        boolean changed=pass.map.begin(eye.x,eye.y,eye.z);
        if (changed)WaterChecks.patch(pass.map,wall,true);
        if(index==1 || index==12){
            var event=new WaterContacts.Kick(WaterContacts.Kind.PLAYER,-.31,0,0,.25f,2.4f,0,0);
            batch=new WaterContacts.Snapshot(index,List.of(new WaterContacts.Batch(index,List.of(event))));
        }
        double seconds=index<11?index*.067:2+(index-11)*.067;
        var cfg=new Config.Water(index!=24,100,100,index==22||index==23?0:100,1,100);
        if(cfg.speed()==0)data.putInt(164,1); // Compare only deterministic transport while frozen.
        if(index>=26) {
            data.position(13*16);
            View.writeAtmosphere(data,eye,3.,Config.parse(ProbeSettings.baseline()),true);
            data.position(Frame.HEADER);
            var emitters=new LightSet();
            for(int i=0;i<10;i++)
                emitters.add(new Geometry.Light((i%5)-2,-.35f,(i/5)-2,.35f,.68f,.45f,.2f,0),0,0,0);
            emitters.write(data);
            WaterChecks.require(data.getInt(Frame.VIEW_BYTES-8)==1,"Dense illumination not enabled");
        }
        pass.prepare(frame,eye,size,seconds,cfg,changed,true,underwater,batch);
        side=data.getInt(Frame.WATER_OFFSET+8);
        WaterChecks.require(pass.sun()==day,"Sun cache activation");
        WaterChecks.require(data.getInt(Frame.WATER_OFFSET+12)==20,"Default harmonic count");
        if(index==24)WaterChecks.require((data.getInt(Frame.WATER_OFFSET)&(WIND|RIPPLES))==0,"Flat mode retained waves");
        return quads;
    }
    private int iceSheet(Frame frame,int variant) {
        day=false;
        eye=new Vec3(0,2.2,3);
        var data=frame.sceneUpload.mapped;
        data.putInt(164,1).putFloat(108,0);
        var b=frame.dynamicUpload.mapped.clear();
        plane(b,-32,32,-4,-32,32,12<<Geometry.EMISSION);
        plane(b,-32,32,1,-32,32,Geometry.GLASS|Geometry.ICE);
        plane(b,-32,32,0,-32,32,Geometry.GLASS|Geometry.ICE|(63<<12));
        if(variant>0) {
            int first=b.position();
            plane(b,-32,32,-.001f,-32,32,Geometry.GLASS|Geometry.WATER|Geometry.SEALED);
            // Half of a slope can lie inside the ray bias, the other half outside.
            if(variant==2)b.putFloat(first+4,-.112f);
        }
        return b.position()/Geometry.QUAD;
    }
    // A uniform wall facing the refracted sun. A strip above the water casts
    // a real shadow across the middle, which the self-shadow fix must retain.
    private int submergedWall(Frame frame,RenderSize size,int variant) {
        day=true;
        eye=new Vec3(0,-3,0);
        var b=frame.dynamicUpload.mapped.clear();
        for(int i=0;i<4;i++)b.putFloat(i>=2?12:-12).putFloat(i==1||i==2?0:-8).putFloat(-3.6f)
                .putFloat(0).putFloat(0).putInt(-1).putInt(0);
        plane(b,-.64f,.64f,.2f,-8,8,0);
        plane(b,-12,12,0,-12,12,Geometry.WATER|Geometry.GLASS);
        var data=frame.sceneUpload.mapped;
        float z=variant==0?.88f:.46f;
        data.putFloat(108,0).putFloat(112,0).putFloat(116,(float)Math.sqrt(1-z*z)).putFloat(120,z)
            .putInt(164,1).putInt(172,1).putFloat(Frame.SHADOW_OFFSET+12,variant==2?0:1);
        if(variant==0)pass.map.invalidate();
        boolean changed=pass.map.begin(eye.x,eye.y,eye.z);
        if(changed)WaterChecks.patch(pass.map,false,false);
        var settings=ProbeSettings.baseline();
        settings.setProperty("waterWaves","false");
        pass.prepare(frame,eye,size,6+variant,Config.parse(settings).water(),changed,true,true,null);
        return 3;
    }
    private void checkWall(ByteBuffer rgba,int variant) {
        double prev=0,jump=0,light=0,shade=0;
        int n=0;
        for(int y=height/5;y<height*4/5;y++){
            double row=0;
            for(int x=0;x<24;x++){
                row+=(rgba.get(4*(y*width+width/4+x)+1)&255)/24.;
                shade+=(rgba.get(4*(y*width+width/2-12+x)+1)&255)/24.;
            }
            if(n++>0)jump=Math.max(jump,Math.abs(row-prev));
            prev=row;light+=row;
        }
        System.out.printf("Submerged wall %d | peak adjacent row jump %.3f, lit %.2f shadow %.2f%n",variant,jump,light/n,shade/n);
        WaterChecks.require(jump<4. && light>shade+12*n,"Underwater self-shadow bands or missing cast shadow");
    }
    private int body(Frame frame,RenderSize size,int variant) {
        day=true;
        eye=new Vec3(0,1.1,3);
        var data=frame.sceneUpload.mapped;
        data.putFloat(108,0).putInt(164,1).putInt(172,0);
        var b=frame.dynamicUpload.mapped.clear();
        plane(b,-12,12,-5,-12,12,0);
        plane(b,-12,12,0,-12,12,Geometry.WATER|Geometry.GLASS);
        // Identical visible geometry with and without the body flag.
        int flags=Geometry.DYNAMIC|Geometry.CUTOUT|(variant==0?0:Geometry.WATER_BODY);
        float x=variant>=2?.35f:0;
        plane(b,x-.56f,x+.56f,-.27f,-.28f,.28f,flags);
        plane(b,x-.56f,x+.56f,.15f,-.28f,.28f,flags);
        plane(b,-.76f,.76f,-.63f,-.52f,.52f,flags|Geometry.PARTICLE);
        if(variant==0)pass.map.invalidate();
        boolean changed=pass.map.begin(eye.x,eye.y,eye.z);
        if(changed)WaterChecks.patch(pass.map,false,false);
        if(variant<=2 || variant==4 || variant==5 || variant==7) {
            int tick=100+variant;
            var hull=WaterBody.of((float)(-Math.PI/2),.08f,.84f,.49f,.20,0,0,.9f);
            var kick=new WaterContacts.Kick(WaterContacts.Kind.BOAT,x,0,0,hull.reach(),.98f,1,0,hull);
            batch=new WaterContacts.Snapshot(tick,List.of(new WaterContacts.Batch(tick,List.of(kick))));
        }
        int gain=switch(variant){case 3->225;case 4,5->0;default->100;};
        var cfg=new Config.Water(true,variant==5?100:0,100,variant==3?0:100,1,gain);
        // Variants 8 and 9 simulate a 1-tick backward server time-sync step (-0.05s)
        // between entity ticks (count == 0) followed by normal forward progression.
        double seconds=switch(variant){case 0->10.;case 8->11.30;case 9->11.32;default->11.+.05*variant;};
        pass.prepare(frame,eye,size,seconds,cfg,changed,true,false,batch);
        side=data.getInt(Frame.WATER_OFFSET+8);
        int actual=data.getInt(Frame.WATER_OFFSET)&(WIND|RIPPLES);
        int expected=switch(variant){case 4,6->0;case 5->WIND;default->RIPPLES;};
        WaterChecks.require(actual==expected,"Interaction toggles or stale replay "+variant);
        return b.position()/Geometry.QUAD;
    }
    private void checkBody(int variant) {
        if(variant==4 || variant==6)return;
        var f=fields.mapped;
        float thickness=0,h=0,foam=0,slope=0;
        for(int i=0;i<CELL_COUNT;i++){
            int start=STATE_OFFSET+side*LEVEL_BYTES+i*STATE_BYTES;
            int surface=SURFACE_OFFSET+8*i;
            float dx=Float.float16ToFloat(f.getShort(surface));
            float dz=Float.float16ToFloat(f.getShort(surface+2));
            slope=Math.max(slope,(float)Math.hypot(dx,dz));
            h=Math.max(h,Math.abs(Float.float16ToFloat(f.getShort(start))));
            thickness=Math.max(thickness,Float.float16ToFloat(f.getShort(start+4)));
            foam=Math.max(foam,Float.float16ToFloat(f.getShort(start+6)));
        }
        System.out.printf("Body GPU %d | height %.4f draft %.4f aeration %.3f slope %.4f%n",variant,h,thickness,foam,slope);
        if(variant==0) {
            proxyHeight=h;
            WaterChecks.require(thickness==0,"Untagged mesh contributed to the wake");
        }
        if(variant==1){
            WaterChecks.require(Math.abs(thickness-.27)<.001 && h>proxyHeight+.01,
                    "Actor volume missing, particle included or mesh had no effect");
            // Dynamic hull must not bake a stale 5 Hz shadow into the static light cache.
            int cx=Math.round((float)(-pass.map.x)*6),cz=Math.round((float)(-pass.map.z)*6);
            int beamWord=f.getInt(BEAM_OFFSET+4*(cz*LIGHT+cx));
            float cachedSun=Float.float16ToFloat((short)(beamWord>>>16));
            WaterChecks.require(cachedSun>.9f,"Dynamic hull baked stale shadow into static water light cache: "+cachedSun);
        }
        if(variant==2){
            wakeSlope=slope;
            WaterChecks.require(Math.abs(thickness-.27)<.001,"Draft changed between simulation substeps");
            WaterChecks.require(h>.01 && h<.171 && foam>.1 && foam<=1 && slope>.04,"Invisible or unstable moving wake");
        }
        if(variant==3)WaterChecks.require(Math.abs(slope/wakeSlope-2.25)<.01,"Frozen independent interaction gain");
        if(variant==5)WaterChecks.require(slope>.001,"Turning off contacts stopped wind");
        if(variant==7){
            syncHeight=h;syncSlope=slope;
            WaterChecks.require(Math.abs(thickness-.27)<.001 && h>.005f && slope>.01f,"Interaction restart");
        }
        if(variant==8)WaterChecks.require(h>syncHeight*.8f && slope>syncSlope*.8f,
                "Small backward server time sync wiped active wake");
        if(variant==9)WaterChecks.require(h>.003f && slope>.005f,
                "Wake failed to continue after backward time sync");
    }
    private int boat(Frame frame,RenderSize size,int variant) {
        day=false;
        eye=new Vec3(0,1.5,0);
        var b=frame.dynamicUpload.mapped.clear();
        plane(b,-20,20,-9,-20,20,12<<Geometry.EMISSION);
        plane(b,-20,20,0,-20,20,Geometry.WATER|Geometry.GLASS);
        var data=frame.sceneUpload.mapped;
        data.putFloat(20,0).putFloat(24,-1).putFloat(36,-1).putFloat(40,0);
        data.putFloat(108,0).putFloat(116,-1).putInt(164,1);
        boolean changed=pass.map.begin(eye.x,eye.y,eye.z);
        if(changed)WaterChecks.patch(pass.map,false,false);
        var cfg=new Config.Water(false,100,100,100,1,100);
        pass.prepare(frame,eye,size,15+variant,cfg,changed,true,false,null);
        var masks=new BoatMasks();
        if(variant!=0){
            int start=b.position();
            // The patch is already posed in camera-relative coordinates.
            plane(b,-.82f,.82f,variant==1?-1.16f:.4f,-.34f,.34f,0);
            masks.add(b,start,new org.joml.Matrix4f());
            b.position(start);
        }
        pass.clipBoats(frame,masks);
        return 2;
    }
    private void checkBoat(ByteBuffer rgba,int variant) {
        int index=4*(width*(height/2)+width/2);
        int center=rgba.get(index)&255,edge=rgba.get(index+4*118)&255;
        if(variant==0){wetCenter=center;wetSide=edge;}
        WaterChecks.require(Math.abs(wetSide-edge)<3,"Hull clipped water outside its beam");
        WaterChecks.require(variant==1?center>wetCenter+45:Math.abs(center-wetCenter)<3,"Water inside boat or between sheets");
    }
    private static void box(ByteBuffer b,float x0,float x1,float y0,float y1,float z0,float z1,int color,int flags) {
        plane(b,x0,x1,y1,z0,z1,flags);
        plane(b,x0,x1,y0,z0,z1,flags);
        for(float z:new float[]{z0,z1})
            for(int i=0;i<4;i++) b.putFloat(i>=2?x1:x0).putFloat(i==1||i==2?y1:y0).putFloat(z)
                .putFloat(0).putFloat(0).putInt(color).putInt(flags);
        for(float x:new float[]{x0,x1})
            for(int i=0;i<4;i++) b.putFloat(x).putFloat(i==1||i==2?y1:y0).putFloat(i>=2?z1:z0)
                .putFloat(0).putFloat(0).putInt(color).putInt(flags);
    }
    // A closed raft straddling y=0 with an active bow crest ahead of it.
    // Parallax displacement in waveHit must never push the water hit inside the hull.
    private int raftEdge(Frame frame,RenderSize size,int variant) {
        day=true;
        eye=new Vec3(0,1.45,0);
        var b=frame.dynamicUpload.mapped.clear();
        plane(b,-16,16,-4,-16,16,0);
        plane(b,-16,16,0,-16,16,Geometry.WATER|Geometry.GLASS);
        box(b,-.625f,.625f,-.06f,.24f,-.875f,.875f,0xffa0e0e0,Geometry.DYNAMIC|Geometry.CUTOUT|Geometry.WATER_BODY);
        var data=frame.sceneUpload.mapped;
        float c=(float)Math.sqrt(.5);
        data.putFloat(20,c).putFloat(24,-c).putFloat(36,-c).putFloat(40,-c);
        data.putFloat(108,0).putFloat(112,.15f).putFloat(116,.92f).putFloat(120,.36f).putInt(164,1).putInt(172,0);
        if(variant==0)pass.map.invalidate();
        boolean changed=pass.map.begin(eye.x,eye.y,eye.z);
        if(changed)WaterChecks.patch(pass.map,false,false);
        int tick=200+variant;
        var hull=WaterBody.of((float)Math.PI,0,.875f,.625f,0,-.40,0,.95f);
        var kick=new WaterContacts.Kick(WaterContacts.Kind.BOAT,0,0,0,hull.reach(),1.8f,0,-1,hull);
        var crest=new WaterContacts.Kick(WaterContacts.Kind.BOAT,0,-1.05,0,.38f,-3.2f,0,-1);
        batch=new WaterContacts.Snapshot(tick,List.of(new WaterContacts.Batch(tick,List.of(kick,crest))));
        var cfg=new Config.Water(true,0,100,100,1,200);
        pass.prepare(frame,eye,size,20.+.08*variant,cfg,changed,true,false,batch);
        return b.position()/Geometry.QUAD;
    }
    private void checkRaftEdge(ByteBuffer rgba,int variant) {
        if(variant==0)return;
        int dark=0,minLuma=255;
        for(int y=height/6;y<height*5/6;y++){
            int c=rgba.getInt(4*(y*width+width/2));
            int luma=(int)(.2126*(c&255)+.7152*((c>>8)&255)+.0722*((c>>16)&255));
            minLuma=Math.min(minLuma,luma);
            if(luma<12)dark++;
        }
        System.out.printf("Raft edge GPU | min centerline luma %d, dark pixels %d%n",minLuma,dark);
        WaterChecks.require(dark==0 && minLuma>20,"Water parallax clipped into solid raft interior (dark="+dark+" min="+minLuma+")");
    }
    // Look 36 blocks ahead. Two impulses straddle the centreline at equal
    // distances. Only the right one belongs to the visible sheet at Y=0.
    private int farWake(Frame frame,RenderSize size,int variant) {
        eye=new Vec3(0,27,0);
        var data=frame.sceneUpload.mapped;
        data.putFloat(12,.15f).putFloat(20,.8f).putFloat(24,-.6f).putFloat(28,.086f)
            .putFloat(36,-.6f).putFloat(40,-.8f).putFloat(108,0).putInt(160,17).putInt(164,1);
        var b=frame.dynamicUpload.mapped.clear();
        plane(b,-16,16,-3.2f,-64,-16,0);
        // Narrow luminous stripes reveal refraction even with all wind disabled.
        for(int i=-16;i<=16;i++)plane(b,i*.375f,i*.375f+.16f,-3,-64,-16,12<<Geometry.EMISSION);
        plane(b,-16,16,0,-64,-16,Geometry.WATER|Geometry.GLASS);
        if(variant==0) {
            float[] tops=new float[16*16*3];
            for(int i=0;i<256;i++) {
                tops[3*i]=(i&15)+.5f;
                tops[3*i+1]=16;
                tops[3*i+2]=(i>>4)+.5f;
            }
            var tile=new WaterMap.Tile(tops);
            for(int sx=-1;sx<=0;sx++)for(int sz=-4;sz<=-2;sz++)
                pass.map.insertTile(SectionPos.asLong(sx,-1,sz),tile);
        }
        boolean changed=pass.map.begin(eye.x,eye.y,eye.z);
        if(changed)pass.map.finish();
        // Each frame spans two engine ticks and six simulation substeps.
        int tick=480+2*variant;
        if(variant==1) {
            var hit=new WaterContacts.Kick(WaterContacts.Kind.ITEM,3,-36,0,.35f,3,0,0);
            var other=new WaterContacts.Kick(WaterContacts.Kind.ITEM,-3,-36,2,.35f,3,0,0);
            batch=new WaterContacts.Snapshot(tick,List.of(new WaterContacts.Batch(tick,List.of(hit,other))));
        }
        if(variant==2)batch=new WaterContacts.Snapshot(tick,batch.recent());
        var cfg=new Config.Water(true,0,100,100,1,variant==0?0:100);
        pass.prepare(frame,eye,size,tick/20.,cfg,changed,pass.map.present(),false,variant==0?null:batch);
        int flags=data.getInt(Frame.WATER_OFFSET);
        WaterChecks.require(pass.map.layers==0 && (flags&(WIND|RIPPLES|WAKES))==(variant==0?0:WAKES),
                "Distant wake without a local water sheet");
        return b.position()/Geometry.QUAD;
    }
    private void checkFarWake(ByteBuffer rgba,int variant) {
        if(variant==0) {
            calm=new int[width*height];
            rgba.asIntBuffer().get(calm);
            return;
        }
        if(variant==1)return; // Allow the initial impulse to propagate.
        int hit=0,other=0;
        for(int y=height/2-28;y<=height/2+28;y++)for(int x=30;x<=118;x++) {
            int i=y*width+width/2;
            if(Math.abs((rgba.getInt(4*(i+x))&255)-(calm[i+x]&255))>10)hit++;
            if(Math.abs((rgba.getInt(4*(i-x))&255)-(calm[i-x]&255))>10)other++;
        }
        System.out.printf("Distant wake GPU | changed pixels on sheet %d, wrong height %d%n",hit,other);
        WaterChecks.require(hit>=8 && other==0,"Invisible distant wake or leak between water heights");
    }
    void copy(VkCommandBuffer cmd) {
        Gpu.copy(cmd,pass.field(),0,fields,0,fields.bytes);
        if(pass.scatter())Gpu.copy(cmd,pass.field(),PATH_OFFSET,lights,0,lights.bytes);
    }
    void verify(int index,ByteBuffer rgba) {
        for(int i=0;i<width*height;i++)WaterChecks.require((rgba.getInt(i*4)>>>24)==255,"Unwritten color");
        if(index>=FAR_FIRST){checkFarWake(rgba,index-FAR_FIRST);return;}
        if(index>=RAFT_FIRST){checkRaftEdge(rgba,index-RAFT_FIRST);return;}
        if(index>=BOAT_FIRST){checkBoat(rgba,index-BOAT_FIRST);return;}
        if(index>=BODY_FIRST){checkBody(index-BODY_FIRST);return;}
        if(index>=WALL_FIRST){checkWall(rgba,index-WALL_FIRST);return;}
        if(index>=ICE_FIRST){
            if(index==ICE_FIRST){
                iceReference=new int[width*height];
                rgba.asIntBuffer().get(iceReference);
                WaterChecks.require(iceReference[width/2]!=iceReference[(height-1)*width+width/2],"No visible ice");
            } else for(int i=0;i<iceReference.length;i++)
                WaterChecks.require(iceReference[i]==rgba.getInt(i*4),"Duplicate ice / water intersection");
            return;
        }
        if(index==22) {
            frozen=new int[width*height];
            rgba.asIntBuffer().get(frozen);
            stationary=new int[LEVEL_BYTES/4];
            fields.mapped.asIntBuffer().get((STATE_OFFSET+side*LEVEL_BYTES)/4,stationary);
        }
        if(index==23) {
            for(int i=0;i<frozen.length;i++)
                WaterChecks.require(frozen[i]==rgba.getInt(4*i),"Frozen wave pixels changed");
            for(int i=0;i<stationary.length;i++)
                WaterChecks.require(stationary[i]==fields.mapped.getInt(STATE_OFFSET+side*LEVEL_BYTES+4*i),"Paused state drift");
        }
        if(!day) {
            int first=BEAM_OFFSET;
            for(int i=0;i<2*LIGHT*LIGHT;i++)
                WaterChecks.require(fields.mapped.getInt(first+4*i)==0,"Stale sunlight after dark");
        }
        if(index==10 || index==19) {
            ByteBuffer f=fields.mapped;
            int stateStart=STATE_OFFSET;
            float left=0,right=0,below=0;
            for(int j=0;j<2;j++)for(int i=0;i<CELL_COUNT;i++) {
                int offset=stateStart+STATE_BYTES*((side*2+j)*CELL_COUNT+i);
                float h=Math.abs(Float.float16ToFloat(f.getShort(offset)));
                float v=Math.abs(Float.float16ToFloat(f.getShort(offset+2)));
                WaterChecks.require(Float.isFinite(h+v) && h<.175f && v<=5,"Wave solver instability");
                float x=pass.map.x+(i%GRID+.5f)/10;
                if(j>0)below=Math.max(below,h+v);
                else if(x>=.75f)right=Math.max(right,h);
                else if(x<0)left=Math.max(left,h);
            }
            WaterChecks.require(left>.0001f && below==0,"Wave loss or cross-floor leak");
            WaterChecks.require(index==10?right==0:right>.0001f,"Closed vs open bank");
            int sunStart=BEAM_OFFSET;
            int focusStart=sunStart+8*LIGHT*LIGHT;
            int blocked=0,lit=0,concentrated=0;
            for(int i=0;i<LIGHT*LIGHT;i++) {
                if(f.getInt(sunStart+4*i)==0)blocked++;else lit++;
                if(f.getInt(focusStart+4*i)>1150)concentrated++;
            }
            WaterChecks.require(blocked>100 && lit>100 && concentrated>80,"Light cache or caustics missing");
            // Periodic projection conserves each wavelength before filtering and highlight roll-off.
            for(int plane=0;plane<2;plane++) {
                long[] sum=new long[3];
                int start=PHOTON_OFFSET+plane*FOCUS*FOCUS*12;
                for(int i=0;i<FOCUS*FOCUS;i++)for(int c=0;c<3;c++)sum[c]+=f.getInt(start+12*i+4*c);
                long expected=4096L*FOCUS*FOCUS;
                for(long channel:sum)WaterChecks.require(Math.abs(channel-expected)<expected/500,"Lost spectral flux");
            }
            float maxLight=0;
            for(int i=0;i<lights.bytes;i+=16) {
                float g=lights.mapped.getFloat(i+4);
                WaterChecks.require(Float.isFinite(g) && g>=0,"Invalid in-scatter");
                maxLight=Math.max(maxLight,g);
            }
            WaterChecks.require(maxLight>.003,"Unlit volume");
            System.out.printf("Water GPU %s | height left %.6f m, right %.6f m, other sheet %.6f | %d shadows, %d focused, peak in-scatter %.4f%n",
                    index==10?"wall":"open",left,right,below,blocked,concentrated,maxLight);
        }
    }
    public void close(){fields.close();lights.close();pass.close();}
}
