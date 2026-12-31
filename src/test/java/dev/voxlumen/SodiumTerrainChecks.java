package dev.voxlumen;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import static dev.voxlumen.Geometry.*;

final class SodiumTerrainChecks {
    // Recorded with Sodium 0.9.4 CompactChunkVertex.getEncoder().write(). The last
    // word includes nonzero block light, material and section bits on every vertex.
    private static final int[] EAST={
        0x1e050180,0,0xff3f3f3f,0x20011001,0x923108f8,
        0x1e058180,0,0xff7f7f7f,0xa7ff1001,0x923158e8,
        0x20058180,0,0xffbfbfbf,0xa7ff97ff,0x9231a8d8,
        0x20050180,0,0xffffffff,0x200197ff,0x9231f8c8
    };
    private static final int[] SLOPE={
        0x1e0a71a1,0,0xffcf7235,0x20015001,0x923108f8,
        0x1e0a71bf,0,0xffcf7235,0xa7ff5001,0x923158e8,
        0x200a79bf,0,0xffcf7235,0xa7ffd7ff,0x9231a8d8,
        0x200a79a1,0,0xffcf7235,0x2001d7ff,0x9231f8c8
    };

    private static void check(boolean ok,String why) {
        if(!ok)throw new AssertionError(why);
    }

    static void run() throws InterruptedException {
        wallTorches();
        var atlas=new BlockSpriteIndex();
        atlas.add(.125f,.25f,.1875f,.3125f,"block/glowstone");
        atlas.add(.625f,.25f,.6875f,.3125f,"block/water_still");
        var source=ByteBuffer.allocate(3*80).order(ByteOrder.nativeOrder());
        for(int word:EAST)source.putInt(word);
        for(int i=0;i<EAST.length;i++)source.putInt(EAST[i]+(i%5==0?32:0));
        for(int k=3;k>=0;k--)for(int i=0;i<5;i++)source.putInt(EAST[5*k+i]);
        var dry=SodiumQuads.decode(source.flip(),0,atlas);
        check(source.position()==0 && dry.count()==3 && dry.materials().length==2,"Sodium model sharing");
        check(BlockLights.cell(dry.faces()[0])==0x723 && BlockLights.cell(dry.faces()[3])==0x724 &&
                BlockLights.cell(dry.faces()[6])==0x724,"Sodium face ownership on integer planes");
        check(plane(corners(dry,0))==1 && plane(corners(dry,1))==0,"Sodium block-local cube faces");
        check(dry.skylight()[0]==0xf0a05000 && dry.shade()[0]==4 && dry.tint(0)==-1,"Sodium sky and cave shading");
        var sources=new BlockLights.Emitter[4096];
        sources[0x723]=new BlockLights.Emitter("glowstone",15,true);
        BlockLights.bind(sources,dry);
        check(BlockLights.finish(sources).getFirst().mask()==2 && (dry.materials()[0]>>>EMISSION&15)==13,
                "Sodium exposed emitter and sprite lookup");
        var out=ByteBuffer.allocate(3*QUAD).order(ByteOrder.nativeOrder());
        dry.write(out);
        check(out.getInt(24)==(0x723<<12|15<<EMISSION) && out.getInt(QUAD+24)==4<<20,
                "Sodium per-instance light ownership");
        var leaves=new LeafFaces();
        leaves.add(3,2,7); leaves.add(4,2,7);
        var full=new Terrain(dry,null,null);
        var culled=leaves.cull(full);
        check(full.quads()==3 && culled.quads()==1,"Sodium leaf culling");

        var water=ByteBuffer.allocateDirect(83).order(ByteOrder.nativeOrder()).position(3);
        for(int word:SLOPE)water.putInt(word);
        water.flip().position(3).putInt(7,1|2<<10|3<<20);
        var wet=SodiumQuads.decode(water,GLASS,atlas);
        water.putInt(11,0);
        check(water.position()==3 && wet.tint(0)==0xffcf7235 && wet.materials()[0]==(GLASS|WATER) &&
                wet.shade()==null && BlockLights.cell(wet.faces()[0])==0x7c5,"Sodium immutable water mesh");
        wet.write(out.clear());
        check(out.getFloat(0)==5.03125f+1f/32768 && out.getFloat(4)==12.875f+2f/32768 &&
                out.getFloat(8)==7f+3f/32768,"Sodium fractional positions");
        check(out.getFloat(12)==.625f && out.getFloat(16)==.25f &&
                out.getFloat(2*STRIDE+12)==.6875f && out.getFloat(2*STRIDE+16)==.3125f,"Sodium UV inset");
        try {
            SodiumQuads.decode(water.limit(82),0,atlas);
            throw new AssertionError("Accepted a truncated Sodium mesh");
        } catch(IllegalArgumentException expected) {}
        var liquid=new Terrain(null,null,wet);
        lifecycle(new SodiumTerrain.Snapshot(full,culled,null),flag->liquid);
    }

    private static void wallTorches() {
        var atlas=new BlockSpriteIndex();
        atlas.add(.125f,.25f,.1875f,.3125f,"block/torch");
        // Bottom cap as encoded by Sodium, rotated around the support plane.
        int unit=1<<15;
        for(int turn=0;turn<4;turn++) {
            var input=ByteBuffer.allocate(80).order(ByteOrder.nativeOrder());
            for(int k=0;k<4;k++) {
                int x=k==0 || k==3 ? -2048 : 2048;
                int z=k<2 ? -1893 : 1892;
                int y=k<2 ? 7951 : 6384;
                for(int r=0;r<turn;r++) {int tmp=x; x=-z-1; z=tmp;}
                x+=16*unit+((turn&1)==0 ? unit/2 : 0);
                z+=16*unit+((turn&1)!=0 ? unit/2 : 0);
                y+=12*unit;
                input.putInt((x>>10)|((y>>10)<<10)|((z>>10)<<20));
                input.putInt((x&1023)|((y&1023)<<10)|((z&1023)<<20));
                input.putInt(-1).putInt(EAST[5*k+3]).putInt(0);
            }
            var mesh=SodiumQuads.decode(input.flip(),CUTOUT,atlas);
            int key=(turn==1?7:8)|(4<<4)|((turn==2?7:8)<<8);
            check(BlockLights.cell(mesh.faces()[0])==key,"Wall torch clipped into its support at turn "+turn);
            var lights=new BlockLights.Emitter[4096];
            lights[key]=new BlockLights.Emitter("wall_torch",14,false);
            BlockLights.bind(lights,mesh);
            int flags=instanceMaterial(mesh.materials()[0],mesh.faces()[0]);
            check((flags>>12&4095)==key && (flags>>8&15)==14,"Wrong wall torch light owner");
        }
    }

    private static void lifecycle(SectionLink first,SectionLink second) throws InterruptedException {
        check(SodiumTerrain.sections().isEmpty() && SodiumTerrain.failure()==null,"Sodium optional at startup");
        var session=SodiumTerrain.open();
        session.publish(-7,first);
        var frame=SodiumTerrain.sections();
        var old=frame.iterator().next();
        check(old.vl$node()==-7 && old.vl$mesh().vl$terrain(true).quads()==1,"Sodium first frame");
        Thread.ofPlatform().start(()->{
            session.publish(-7,second);
            session.publish(0,first);
        }).join();
        check(frame.size()==1 && old.vl$mesh()==first,"Sodium extraction mutated the current frame");
        check(SodiumTerrain.sections().size()==2 && old.vl$mesh()==second,"Sodium replacement");
        session.publish(-7,null);
        session.unload(0);
        check(SodiumTerrain.sections().iterator().next()==old && old.vl$mesh()==null,"Sodium empty rebuild");
        session.publish(-7,first);
        session.unload(-7);
        session.publish(-7,second);
        var replacement=SodiumTerrain.sections().iterator().next();
        check(replacement!=old && old.vl$mesh()==null && replacement.vl$mesh()==second,"Sodium unload and reload");
        var next=SodiumTerrain.open();
        next.publish(-7,first);
        session.close();
        var current=SodiumTerrain.sections().iterator().next();
        check(replacement.vl$mesh()==null && current.vl$mesh()==first,"Sodium overlapping dimension transitions");
        next.close();
        check(current.vl$mesh()==null && SodiumTerrain.sections().isEmpty(),"Sodium world teardown");
    }
}
