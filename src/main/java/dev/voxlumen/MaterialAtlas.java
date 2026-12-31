package dev.voxlumen;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.*;
import net.minecraft.util.PngInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.system.MemoryUtil;
import java.io.IOException;
import java.nio.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static dev.voxlumen.AtlasTransfers.Sequence;

/** Compact companion maps, addressed from the original stitched atlas. All offsets are uint indices. */
final class MaterialAtlas {
    private static final int CELL=32, MAX_WORDS=64<<20;
    private final int width,height,columns;
    private final List<Tile> tiles=new ArrayList<>();
    private int metadata;

    MaterialAtlas(int width,int height) {
        if(width<1 || height<1 || width>65535 || height>65535)throw new IllegalArgumentException("Atlas size");
        this.width=width;
        this.height=height;
        columns=Math.ceilDiv(width,CELL);
        metadata=4+columns*Math.ceilDiv(height,CELL);
    }

    private record Tile(int x,int y,int w,int h,Sheet normal,Sheet spec) {}
    record Sheet(Identifier id,Resource resource,int w,int h,int columns,int rows,Sequence sequence) {
        long words(int shift) {
            return 4L+(long)columns*rows*stride(Math.max(1,w>>shift),Math.max(1,h>>shift));
        }
    }

    void add(ResourceProvider resources,Identifier name,int x,int y,int w,int h,Sequence base,int rows) {
        if(x<0 || y<0 || w<1 || h<1 || x+w>width || y+h>height)return;
        String path=name.getPath();
        if(path.endsWith("_n") || path.endsWith("_s"))return;
        Sheet normal=read(resources,name.withSuffix("_n.png"),w,h,base,rows);
        Sheet spec=read(resources,name.withSuffix("_s.png"),w,h,base,rows);
        if(normal==null && spec==null)return;
        tiles.add(new Tile(x,y,w,h,normal,spec));
        int cells=((x+w-1)/CELL-x/CELL+1)*((y+h-1)/CELL-y/CELL+1);
        metadata=Math.addExact(metadata,4*cells+2);
    }

    private static Sheet read(ResourceProvider resources,Identifier id,int width,int height,Sequence base,int rows) {
        var resource=resources.getResource(id).orElse(null);
        if(resource==null)return null;
        try(var input=resource.open()) {
            var info=PngInfo.fromStream(input);
            int w=info.width(),h=info.height();
            if(w<=0 || h<=0 || (long)w*h>16L<<20)throw new IOException("Invalid or oversized material sheet");
            var meta=resource.metadata().getSection(AnimationMetadataSection.TYPE).orElse(null);
            int nx=1,ny=1;
            Sequence sequence=null;
            if(meta!=null) {
                var frame=meta.calculateFrameSize(w,h);
                if(w%frame.width()!=0 || h%frame.height()!=0)throw new IOException("Partial frame");
                nx=w/frame.width();
                ny=h/frame.height();
                var frames=meta.frames().orElse(List.of());
                int count=frames.isEmpty()?nx*ny:frames.size();
                if(count>65536)throw new IOException("Too many animation frames");
                int[] indices=new int[count],times=new int[count];
                for(int i=0;i<count;i++) {
                    indices[i]=frames.isEmpty()?i:frames.get(i).index();
                    times[i]=frames.isEmpty()?meta.defaultFrameTime():frames.get(i).timeOr(meta.defaultFrameTime());
                    if(indices[i]<0 || indices[i]>=nx*ny || times[i]<1)throw new IOException("Invalid animation frame");
                }
                sequence=new Sequence(indices,times,nx,meta.interpolatedFrames());
            } else if(base!=null && rows>0 && w%base.columns()==0 && h%rows==0
                    && (long)(w/base.columns())*height==(long)(h/rows)*width) {
                nx=base.columns();
                ny=rows;
                sequence=base;
            }
            if(w/nx>65535 || h/ny>65535)throw new IOException("Invalid frame size");
            return new Sheet(id,resource,w/nx,h/ny,nx,ny,sequence);
        } catch(IOException | RuntimeException e) {
            Config.LOG.warn("Ignoring LabPBR {}: {}",id,e.toString());
            return null;
        }
    }

    private long words(int shift) {
        long count=metadata;
        for(var tile:tiles) {
            if(tile.normal!=null)count+=tile.normal.words(shift);
            if(tile.spec!=null)count+=tile.spec.words(shift);
        }
        return count;
    }

    static int stride(int w,int h) {
        int pixels=w*h;
        for(int level=1;level<=6 && Math.min(w,h)>1;level++) {
            w>>=1;
            h>>=1;
            pixels+=w*h;
        }
        return pixels;
    }

    // The grid points to short per-cell lists. UV edges need not be cell aligned.
    List<Animation> write(IntBuffer out,int shift,long ticks,BooleanSupplier discarded) {
        var animations=new ArrayList<Animation>();
        out.put(width).put(height).put(columns).put(CELL);
        for(int i=4;i<4+columns*Math.ceilDiv(height,CELL);i++)out.put(0);
        int cursor=out.position();
        out.position(metadata);
        for(var tile:tiles) {
            if(discarded.getAsBoolean())return null;
            int normal=pack(out,tile.normal,false,shift,ticks,animations);
            int spec=pack(out,tile.spec,true,shift,ticks,animations);
            if(normal==0 && spec==0)continue;
            int maps=cursor;
            out.put(cursor++,normal).put(cursor++,spec);
            for(int y=tile.y/CELL;y<=(tile.y+tile.h-1)/CELL;y++) {
                for(int x=tile.x/CELL;x<=(tile.x+tile.w-1)/CELL;x++) {
                    int cell=4+y*columns+x;
                    int next=out.get(cell);
                    out.put(cell,cursor);
                    out.put(cursor++,tile.x|(tile.y<<16)).put(cursor++,tile.w|(tile.h<<16))
                            .put(cursor++,maps).put(cursor++,next);
                }
            }
        }
        return animations;
    }

    static final class Animation {
        private final Sequence sequence;
        private final int header,pixels,stride;
        private final long period;
        private long tick=-1;
        private int first=-1,second=-1,mix=-1;
        Animation(Sequence sequence,int header,int stride) {
            this.sequence=sequence;
            this.header=header;
            this.pixels=header+4;
            this.stride=stride;
            long sum=0;
            for(int t:sequence.durations())sum+=t;
            period=sum;
        }
        long offset() { return (header+1L)*4; }
        boolean advance(long time,IntBuffer update) {
            if(tick==time)return false;
            tick=time;
            long local=time%period;
            int frame=0;
            while(local>=sequence.durations()[frame])local-=sequence.durations()[frame++];
            int a=pixels+stride*sequence.indices()[frame];
            int b=sequence.interpolate()?pixels+stride*sequence.indices()[(frame+1)%sequence.indices().length]:a;
            int f=a==b?0:(int)(local*256/sequence.durations()[frame]);
            if(first==a && second==b && mix==f)return false;
            first=a;
            second=b;
            mix=f;
            update.put(0,a).put(1,b).put(2,256+f);
            return true;
        }
    }

    private static int pack(IntBuffer out,Sheet sheet,boolean specular,int shift,long ticks,List<Animation> animations) {
        if(sheet==null)return 0;
        int header=out.position();
        try(var input=sheet.resource.open();var image=NativeImage.read(input)) {
            if(image.getWidth()!=sheet.w*sheet.columns || image.getHeight()!=sheet.h*sheet.rows)
                throw new IOException("Sheet dimensions changed");
            int w=Math.max(1,sheet.w>>shift),h=Math.max(1,sheet.h>>shift);
            out.put(w|(h<<16)).put(header+4).put(header+4).put(0);
            var raw=image.getPixelBytes().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            for(int row=0;row<sheet.rows;row++)for(int col=0;col<sheet.columns;col++) {
                int start=out.position(),x0=col*sheet.w,y0=row*sheet.h;
                for(int y=0;y<h;y++) {
                    int src=(y0+(int)((y+.5)*sheet.h/h))*image.getWidth()+x0;
                    if(!specular && w==sheet.w)out.put(raw.slice(src,w));
                    else for(int x=0;x<w;x++) {
                        int texel=raw.get(src+(int)((x+.5)*sheet.w/w));
                        // LabPBR 1.3 ignores 255 (including RGB images). Clear before filtering.
                        out.put(specular && (texel>>>24)==255?texel&0xffffff:texel);
                    }
                }
                mipmaps(out,start,w,h,specular);
            }
            if(sheet.sequence!=null) {
                var animation=new Animation(sheet.sequence,header,stride(w,h));
                animation.advance(ticks,out.slice(header+1,3));
                if(sheet.sequence.indices().length>1)animations.add(animation);
            }
            return header;
        } catch(IOException | RuntimeException e) {
            out.position(header);
            Config.LOG.warn("Ignoring LabPBR {}: {}",sheet.id,e.toString());
            return 0;
        }
    }

    private static void mipmaps(IntBuffer out,int start,int w,int h,boolean specular) {
        for(int level=1;level<=6 && Math.min(w,h)>1;level++) {
            int next=out.position();
            for(int y=0;y<h/2;y++)for(int x=0;x<w/2;x++) {
                int p=start+2*(x+w*y);
                out.put(average(out.get(p),out.get(p+1),out.get(p+w),out.get(p+w+1),specular));
            }
            start=next;
            w>>=1;
            h>>=1;
        }
    }

    static int average(int a,int b,int c,int d,boolean specular) {
        int mask=0x00ff00ff;
        int rb=((a&mask)+(b&mask)+(c&mask)+(d&mask)+0x20002)>>>2;
        int ga=(((a>>>8)&mask)+((b>>>8)&mask)+((c>>>8)&mask)+((d>>>8)&mask)+0x20002)>>>2;
        int result=(rb&mask)|((ga&mask)<<8);
        if(!specular)return result;
        // Never synthesize a metal ID or mix porosity with subsurface scattering.
        int g=filter(a>>>8&255,b>>>8&255,c>>>8&255,d>>>8&255,230);
        int blue=filter(a>>>16&255,b>>>16&255,c>>>16&255,d>>>16&255,65);
        return (result&0xff0000ff)|(g<<8)|(blue<<16);
    }

    private static int filter(int a,int b,int c,int d,int split) {
        int upper=(a>=split?1:0)+(b>=split?1:0)+(c>=split?1:0)+(d>=split?1:0);
        if(split==230 && upper>=2) {
            // Prefer a repeated ID, then the first metal in a tied footprint.
            if(a>=split && (a==b || a==c || a==d))return a;
            if(b>=split && (b==c || b==d))return b;
            if(c>=split && c==d)return c;
            return a>=split?a:b>=split?b:c;
        }
        boolean high=upper>=2;
        int n=high?upper:4-upper;
        int sum=((a>=split)==high?a:0)+((b>=split)==high?b:0)
                +((c>=split)==high?c:0)+((d>=split)==high?d:0);
        return (sum+n/2)/n;
    }

    Prepared prepare(BooleanSupplier discarded) {
        if(tiles.isEmpty())return null;
        int shift=0;
        while(shift<16 && words(shift)>MAX_WORDS)shift++;
        if(words(shift)>MAX_WORDS)throw new IllegalArgumentException("Material atlas exceeds memory budget");
        int bytes=(int)words(shift)*4;
        var pixels=MemoryUtil.memCalloc(bytes);
        try {
            var out=pixels.asIntBuffer();
            var animations=write(out,shift,0,discarded);
            if(animations==null || out.position()==metadata) {
                MemoryUtil.memFree(pixels);
                return null;
            }
            return new Prepared(pixels.limit(out.position()*4),animations,tiles.size(),shift,coverage());
        } catch(Throwable error) {
            MemoryUtil.memFree(pixels);
            throw error;
        }
    }

    // An item atlas can have thousands of sprites but only a handful of
    // companion maps. Keep their original UV ranges without retaining sheets.
    Coverage coverage() {
        if(tiles.size()>32)return null;
        var bounds=new float[4*tiles.size()];
        int i=0;
        for(var tile:tiles) {
            bounds[i++]=(float)tile.x/width;
            bounds[i++]=(float)tile.y/height;
            bounds[i++]=(float)(tile.x+tile.w)/width;
            bounds[i++]=(float)(tile.y+tile.h)/height;
        }
        return new Coverage(bounds);
    }

    record Coverage(float[] bounds) {
        boolean used(ByteBuffer quads,int slot) {
            // Terrain also samples slot zero, independently of the dynamic mesh.
            if(slot==0 || quads==null)return true;
            int mask=Geometry.DYNAMIC|Geometry.PARTICLE|(127<<Geometry.TEXTURE);
            int match=Geometry.DYNAMIC|(slot<<Geometry.TEXTURE);
            for(int i=0;i<quads.position();i+=Geometry.QUAD) {
                // Triangle material words come from vertices 0 and 2.
                if((quads.getInt(i+24)&mask)!=match && (quads.getInt(i+2*Geometry.STRIDE+24)&mask)!=match)continue;
                float u0=1,v0=1,u1=0,v1=0;
                for(int j=i;j<i+Geometry.QUAD;j+=Geometry.STRIDE) {
                    float u=quads.getFloat(j+12),v=quads.getFloat(j+16);
                    u0=Math.min(u0,u); v0=Math.min(v0,v);
                    u1=Math.max(u1,u); v1=Math.max(v1,v);
                }
                // Enclose the interpolated UV, including rounding at tile
                // edges. Wrapped or non-finite coordinates keep the full path.
                float pad=1e-5f;
                if(!(u0>pad && v0>pad && u1<1-pad && v1<1-pad))return true;
                for(int j=0;j<bounds.length;j+=4)
                    if(u1+pad>=bounds[j] && v1+pad>=bounds[j+1] && u0-pad<=bounds[j+2] && v0-pad<=bounds[j+3])return true;
            }
            return false;
        }
    }

    record Prepared(ByteBuffer pixels,List<Animation> animations,int sprites,int shift,Coverage coverage) implements AutoCloseable {
        LabPbr.Material upload(Gpu gpu,VkCommandBuffer cmd,LabPbr.Atlas atlas,Identifier id) {
            int bytes=pixels.remaining();
            var staging=gpu.upload(bytes,Gpu.UPLOAD);
            try {
                staging.mapped.put(pixels.duplicate());
                if(atlas!=null)for(var animation:animations)
                    animation.advance(atlas.ticks(),staging.mapped.slice((int)animation.offset(),12)
                            .order(ByteOrder.nativeOrder()).asIntBuffer());
                var buffer=gpu.buffer(bytes,Gpu.STORAGE|Gpu.COPY);
                Gpu.copy(cmd,staging,0,buffer,0,bytes);
                if(atlas!=null)Config.LOG.info("LabPBR | {} | {} sprites, {} animated maps, {} KiB, scale 1/{}",
                        id,sprites,animations.size(),bytes/1024,1<<shift);
                return new LabPbr.Material(buffer,atlas,animations,atlas==null?null:coverage);
            } finally {
                gpu.later(staging::close);
            }
        }
        public void close() { MemoryUtil.memFree(pixels); }
    }
}
