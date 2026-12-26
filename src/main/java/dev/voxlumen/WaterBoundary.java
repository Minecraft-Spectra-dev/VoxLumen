package dev.voxlumen;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.IceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.material.FluidIds;
import static dev.voxlumen.Geometry.*;

/** Classify each interface on the section worker, including the one-block halo.
 * On a solid/liquid contact only the solid owns the transition. Tracing the
 * inset water quad as well would make the exit medium depend on viewing angle. */
public final class WaterBoundary {
    private WaterBoundary() {}
    static final int JOIN=1<<30;
    static final int GLASS_BLOCK=16;
    private static final int SHARED=10, INTERNAL=11;
    private static final Direction[] SIDE={Direction.WEST,Direction.EAST,Direction.DOWN,
            Direction.UP,Direction.NORTH,Direction.SOUTH};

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
    // 0..9 are water heights in ninths. Special codes join two solid media.
    private static int tag(int pos,int code) {
        return 0x80000000|JOIN|(pos&0xffffff)|(code<<24);
    }
    static int material(int model,int pos) {
        if((model&WATER)!=0)return model|SEALED;
        int code=(pos>>>24)&15;
        if(code==INTERNAL)return GLASS|SEALED;
        if(code==SHARED)return GLASS|ICE|ICE_GLASS;
        int solid=(pos&(GLASS_BLOCK<<24))==0?ICE:FULL_GLASS|(model&(31<<GLASS_COLOR));
        return GLASS|solid|((code*7)<<12);
    }
    public static boolean glassBlock(Block block){
        // Panes have a real fluid volume in their own cell when waterlogged.
        return block instanceof TransparentBlock || block instanceof SlimeBlock;
    }

    public static void bind(SectionPos section,RenderSectionRegion region,SectionCompiler.Results results) {
        var at=new BlockPos.MutableBlockPos();
        var origin=section.origin();
        Cells cells=(x,y,z)->{
            var state=region.getBlockState(at.setWithOffset(origin,x,y,z));
            if(state.getBlock() instanceof IceBlock)return ICE;
            if(glassBlock(state.getBlock()))return GLASS_BLOCK;
            var water=state.getFluidState();
            return water.is(FluidIds.WATER)?Math.round(9*water.getHeight(region,at)):0;
        };
        // Clear glass is usually CUTOUT, stained glass and ice are TRANSLUCENT.
        for(var entry:results.renderedLayers.entrySet()) {
            if(entry.getKey()==ChunkSectionLayer.SOLID)continue;
            var layer=((LayerLink)entry.getValue()).vl$get();
            if(layer!=null)bind(layer,cells);
        }
    }

    // Section-local coordinates include a one-block halo. Values are ICE,
    // GLASS_BLOCK, zero for dry cells, or the water height in ninths.
    @FunctionalInterface interface Cells { int get(int x,int y,int z); }

    static void bind(Layer layer,Cells cells) {
        int[] faces=layer.faces(),materials=layer.materials();
        int last=-1,solid=0;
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
            if(!liquid && solid!=ICE && solid!=GLASS_BLOCK)continue;
            var side=SIDE[planeOf(layer,model)];
            int neighbor=cells.get(x+side.getStepX(),y+side.getStepY(),z+side.getStepZ());
            boolean block=neighbor==ICE || neighbor==GLASS_BLOCK;
            if(liquid){
                // Keep the free surface in a real gap above a shallow stream.
                if(block && (side!=Direction.UP || cells.get(x,y,z)>=8))faces[i]=tag(position,9);
            } else {
                int code;
                if(block)code=neighbor==solid?INTERNAL:SHARED;
                else if(side==Direction.DOWN)code=neighbor>=8?9:0;
                else if(side==Direction.UP)code=neighbor>0?9:0;
                else code=neighbor;
                faces[i]=tag(position,(solid==ICE?0:GLASS_BLOCK)|code);
            }
        }
    }
}
