package dev.voxlumen;

import net.minecraft.world.phys.Vec3;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.nio.ByteBuffer;
import java.util.List;
import static dev.voxlumen.WaterPass.*;
import static org.lwjgl.vulkan.VK12.*;

/** Read back the shipped wave, caustic and scattering buffers. Runs only with gpuCase=water. */
final class WaterProbe implements AutoCloseable {
    static final int ICE_FIRST=32, WALL_FIRST=ICE_FIRST+3, FRAMES=WALL_FIRST+3;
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
        var cfg=new Config.Water(index!=24,100,100,index==22||index==23?0:100,1);
        if(cfg.speed()==0)data.putInt(164,1); // Compare only deterministic transport while frozen.
        if(index>=26) {
            data.position(13*16);
            View.writeAtmosphere(data,eye,3.,Config.defaults(),true);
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
        var settings=Config.defaults().properties();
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
    void copy(VkCommandBuffer cmd) {
        Gpu.copy(cmd,pass.field(),0,fields,0,fields.bytes);
        if(day)Gpu.copy(cmd,pass.field(),PATH_OFFSET,lights,0,lights.bytes);
    }
    void verify(int index,ByteBuffer rgba) {
        for(int i=0;i<width*height;i++)WaterChecks.require((rgba.getInt(i*4)>>>24)==255,"Unwritten color");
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
            stationary=new int[CELL_COUNT*2];
            fields.mapped.asIntBuffer().get(STATE_OFFSET/4+side*CELL_COUNT*2,stationary);
        }
        if(index==23) {
            for(int i=0;i<frozen.length;i++)
                WaterChecks.require(frozen[i]==rgba.getInt(4*i),"Frozen wave pixels changed");
            for(int i=0;i<stationary.length;i++)
                WaterChecks.require(stationary[i]==fields.mapped.getInt(STATE_OFFSET+4*(side*CELL_COUNT*2+i)),"Paused state drift");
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
                int offset=stateStart+4*((side*2+j)*CELL_COUNT+i);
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
            int sunStart=stateStart+32*CELL_COUNT;
            int focusStart=sunStart+8*LIGHT*LIGHT;
            int blocked=0,lit=0,concentrated=0;
            for(int i=0;i<LIGHT*LIGHT;i++) {
                if(f.getInt(sunStart+4*i)==0)blocked++;else lit++;
                if(f.getInt(focusStart+4*i)>1150)concentrated++;
            }
            WaterChecks.require(blocked>100 && lit>100 && concentrated>80,"Light cache or caustics missing");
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
