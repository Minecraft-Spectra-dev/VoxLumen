package dev.voxlumen;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.IceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.WaterloggedTransparentBlock;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.material.FluidIds;
import java.util.Arrays;
import java.util.BitSet;
import static dev.voxlumen.Geometry.*;

/** Classify each interface on the section worker, including the one-block halo.
 * On a solid/liquid contact only the solid owns the transition. Tracing the
 * inset water quad as well would make the exit medium depend on viewing angle. */
public final class WaterBoundary {
    private WaterBoundary() {}
    static final int JOIN=1<<30;
    static final int GLASS_BLOCK=16, OPAQUE=1<<28;
    private static final int SHARED=10, INTERNAL=11, FILTER=32;
    private static final Direction[] SIDE={Direction.WEST,Direction.EAST,Direction.DOWN,
            Direction.UP,Direction.NORTH,Direction.SOUTH};
    // Four horizontal edges of a sealed top face: dx, dz, x0, z0, x1, z1, cornerA, cornerB.
    // Corner indices use cz*2 + cx where (0,0)=0, (1,0)=1, (0,1)=2, (1,1)=3.
    private static final int[][] EDGES={
            {-1,0, 0,0, 0,1, 0,2},
            { 1,0, 1,1, 1,0, 3,1},
            { 0,-1, 1,0, 0,0, 1,0},
            { 0, 1, 0,1, 1,1, 2,3}
    };
    private static int waterHeight(int cell) { return cell>=0 && cell<=9 ? cell : 0; }

    static int planeOf(Layer layer,int model) {
        for(int axis=0;axis<3;axis++){
            float low=2,high=-1;
            for(int k=0;k<4;k++){
                float c=layer.coordinate(model,k,axis);
                low=Math.min(low,c);high=Math.max(high,c);
            }
            if(high<.01f)return 2*axis;
            if(low>.99f)return 2*axis+1;
        }
        return 3; // Non-planar liquid top.
    }

    static int mark(int pos,float waterHeight){
        return tag(pos,Math.clamp(Math.round(waterHeight*9),0,9));
    }
    // The high byte belongs to this instance, not to the shared baked model.
    // 0..9 are water heights in ninths. A filter stores a neighboring
    // dye in the five bits otherwise used by the glass flag and height.
    private static int tag(int pos,int code) {
        return 0x80000000|JOIN|(pos&0xffffff)|(code<<24);
    }
    static int material(int model,int pos) {
        if((model&WATER)!=0)return model|SEALED;
        if((pos&(FILTER<<24))!=0) {
            // The larger dye ID is always in the regular slot, so tinted
            // glass (17) also blocks light at a colored internal interface.
            int other=(pos>>>24)&31;
            int own=(model>>>GLASS_COLOR)&31;
            return GLASS|GLASS_JOIN|(other<<GLASS_COLOR)|((own<other?own:0)<<12);
        }
        int code=(pos>>>24)&15;
        if(code==INTERNAL)return GLASS|SEALED;
        if(code==SHARED)return GLASS|ICE|ICE_GLASS;
        int solid=(pos&(GLASS_BLOCK<<24))==0?ICE:FULL_GLASS|(model&(31<<GLASS_COLOR));
        return GLASS|solid|((code*7)<<12);
    }
    public static boolean glassBlock(Block block){
        // Grates (waxed and weathering) are TransparentBlock subclasses, but
        // their cutout faces and the fluid in their holes are separate surfaces.
        return block instanceof SlimeBlock ||
                (block instanceof TransparentBlock && !(block instanceof WaterloggedTransparentBlock));
    }
    static int glassCell(String id) {
        return GLASS_BLOCK|((glass(id)>>>GLASS_COLOR)<<5);
    }
    private static boolean dielectric(int cell) {return cell==ICE || (cell&GLASS_BLOCK)!=0;}

    static Cells cells(SectionPos section,BlockAndTintGetter region) {
        var at=new BlockPos.MutableBlockPos();
        var origin=section.origin();
        return (x,y,z)->{
            var state=region.getBlockState(at.setWithOffset(origin,x,y,z));
            if(state.getBlock() instanceof IceBlock)return ICE;
            if(glassBlock(state.getBlock()))return glassCell(BlockLights.name(state));
            var water=state.getFluidState();
            if(water.is(FluidIds.WATER))return Math.round(9*water.getHeight(region,at));
            return state.isSolidRender()?OPAQUE:0;
        };
    }
    public static void bind(SectionPos section,RenderSectionRegion region,SectionCompiler.Results results) {
        var cells=cells(section,region);
        // Clear glass is usually CUTOUT, stained glass and ice are TRANSLUCENT.
        for(var entry:results.renderedLayers.entrySet()) {
            if(entry.getKey()==ChunkSectionLayer.SOLID)continue;
            var link=(LayerLink)entry.getValue();
            var layer=link.vl$get();
            if(layer!=null) {
                var bound=bind(layer,cells);
                if(bound!=layer)link.vl$set(bound);
            }
        }
    }

    // Section-local coordinates include a one-block halo. Values are ICE,
    // GLASS_BLOCK | dye<<5, OPAQUE, zero for air/non-solid, or water in ninths.
    @FunctionalInterface interface Cells { int get(int x,int y,int z); }

    static Layer bind(Layer layer,Cells cells) {
        int[] faces=layer.faces(),materials=layer.materials();
        int last=-1,solid=0;
        BitSet lipped=null;
        float[] lipVerts=null;
        int[] lipTints=null;
        int lipCount=0;
        float[] cornerH=new float[4];
        for(int i=0;i<faces.length;i+=3) {
            int model=faces[i+2],flags=materials[model];
            int position=faces[i],cell=BlockLights.cell(position);
            int x=cell&15,y=(cell>>4)&15,z=cell>>8;
            // A pack can use unrelated atlas names for ice or clear glass.
            boolean liquid=(flags&WATER)!=0;
            if(!liquid && cell!=last){
                solid=cells.get(x,y,z);
                last=cell;
            }
            if(!liquid && !dielectric(solid))continue;
            var side=SIDE[planeOf(layer,model)];
            int neighbor=cells.get(x+side.getStepX(),y+side.getStepY(),z+side.getStepZ());
            boolean block=dielectric(neighbor);
            if(liquid){
                // Keep the free surface in a real gap above a shallow stream.
                if(block && (side!=Direction.UP || waterHeight(cells.get(x,y,z))>=8)){
                    faces[i]=tag(position,9);
                    // Sealing the top face raises this water cell to y+1. Close any exposed
                    // vertical strip [ha..1, hb..1] facing air or an air-capped water cell
                    // so rays cannot slip under glass/ice without entering water.
                    if(side==Direction.UP && cell>=0 && cell<4096) {
                        if(lipped==null) lipped=new BitSet(4096);
                        if(!lipped.get(cell)) {
                            lipped.set(cell);
                            Arrays.fill(cornerH,1f);
                            for(int k=0;k<4;k++) {
                                int cx=layer.coordinate(model,k,0)>.5f?1:0;
                                int cz=layer.coordinate(model,k,2)>.5f?1:0;
                                cornerH[cz*2+cx]=layer.coordinate(model,k,1);
                            }
                            float bx=channel(position),by=channel(position>>>8),bz=channel(position>>>16);
                            int tint=layer.tint(i/3);
                            for(int[] e:EDGES) {
                                float ha=cornerH[e[6]],hb=cornerH[e[7]];
                                if(ha>=.9999f && hb>=.9999f)continue;
                                int nx=x+e[0],nz=z+e[1];
                                int adj=cells.get(nx,y,nz);
                                boolean closed=dielectric(adj) || adj==OPAQUE || waterHeight(adj)>=9;
                                if(!closed && waterHeight(adj)>=8) {
                                    int above=cells.get(nx,y+1,nz);
                                    closed=dielectric(above);
                                }
                                if(closed)continue;
                                if(lipTints==null) {
                                    lipVerts=new float[48];
                                    lipTints=new int[4];
                                } else if(lipCount==lipTints.length) {
                                    lipVerts=Arrays.copyOf(lipVerts,lipVerts.length*2);
                                    lipTints=Arrays.copyOf(lipTints,lipTints.length*2);
                                }
                                int o=lipCount*12;
                                float x0=bx+e[2],z0=bz+e[3],x1=bx+e[4],z1=bz+e[5],top=by+1f;
                                lipVerts[o]=x0;   lipVerts[o+1]=by+ha; lipVerts[o+2]=z0;
                                lipVerts[o+3]=x1; lipVerts[o+4]=by+hb; lipVerts[o+5]=z1;
                                lipVerts[o+6]=x1; lipVerts[o+7]=top;   lipVerts[o+8]=z1;
                                lipVerts[o+9]=x0; lipVerts[o+10]=top;  lipVerts[o+11]=z0;
                                lipTints[lipCount++]=tint;
                            }
                        }
                    }
                }
            } else {
                int w=waterHeight(neighbor);
                int code;
                if((solid&neighbor&GLASS_BLOCK)!=0) {
                    // The two colors can live in different render layers or
                    // sections. Only the lower ID owns the coincident filter.
                    // Equal colors remain a single continuous medium.
                    faces[i]=tag(position,solid<neighbor?FILTER|(neighbor>>>5):INTERNAL);
                    continue;
                }
                if(block)code=neighbor==solid?INTERNAL:SHARED;
                else if(neighbor==OPAQUE)code=INTERNAL;
                else if(side==Direction.DOWN)code=w>=8?9:0;
                else if(side==Direction.UP)code=w>0?9:0;
                else code=w;
                faces[i]=tag(position,(solid==ICE?0:GLASS_BLOCK)|code);
            }
        }
        return lipCount==0?layer:new JoinedLayer(layer,Arrays.copyOf(lipVerts,lipCount*12),Arrays.copyOf(lipTints,lipCount));
    }
}
