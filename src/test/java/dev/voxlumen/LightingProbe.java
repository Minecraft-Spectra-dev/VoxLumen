package dev.voxlumen;

import java.nio.ByteBuffer;
import static dev.voxlumen.Geometry.*;

/** Synthetic white atlas and independent world/hand instances. Compare actual Vulkan output. */
final class LightingProbe {
    private static final int SOLID_WALL=56, SPECTATOR=57, SPECTATOR_SHADOW=58;
    private static final int DECK=SPECTATOR_SHADOW+1, OTHER_BOAT=DECK+1;
    private static final int FILL_FIRST=OTHER_BOAT+1;
    static final int GLASS_FIRST=FILL_FIRST+FillProbe.FRAMES, OWNER_FIRST=GLASS_FIRST+GlassProbe.FRAMES;
    private static final int CAVE_FIRST=OWNER_FIRST+4;
    private enum Range {
        SINGLE, OFF, DENSE, OUTSIDE, CROWDED,
        GAP, CENTER, BLOCKED, OTHER_CELL, BRIGHT;
        boolean torch() { return ordinal()>=GAP.ordinal(); }
        float shift() { return this==CENTER?.09375f:0; }
    }
    private static final int RANGE_FIRST=CAVE_FIRST+CaveProbe.FRAMES;
    static final int FRAMES=RANGE_FIRST+Range.values().length;
    static int opaqueQuads(int f) {
        if(f>=CAVE_FIRST)return 1;
        if(f>=OWNER_FIRST)return f==OWNER_FIRST+1 ? 1 : 2;
        return f>=SOLID_WALL && f<=SPECTATOR_SHADOW ? 2 : 0;
    }
    static int opaqueOwners(int f) {
        if(f<OWNER_FIRST || f>=CAVE_FIRST)return -1;
        return switch(f-OWNER_FIRST) {
            case 0 -> ownerBit(4095); // Same opaque cell.
            case 1 -> 0;              // Own shell in cutout group.
            case 2 -> ownerBit(3);    // Hash collision, unrelated emitter.
            default -> ownerBit(21);  // An ordinary opaque blocker.
        };
    }
    private static int selfCount;
    static int selfQuads() { return selfCount; }
    private static final int[] fullHands=new int[384*216];
    private static int[] prior;
    private static int edgeValue;
    private static void shadows(ByteBuffer scene,int width,int smooth) {
        View.writeShadows(scene.duplicate().order(scene.order()).position(16*16),width,smooth);
    }
    private static int legacyJump,pcfWidth;
    private static int base,previousWidth,openWater;
    private static void quad(ByteBuffer b,float x0,float x1,float z,int color,int flags) {
        for(int i=0;i<4;i++) b.putFloat(i==0||i==3?x0:x1).putFloat(i<2?-4:4).putFloat(z)
                .putFloat(0).putFloat(0).putInt(color).putInt(flags);
    }
    private static void light(LightSet s,float x,float r,float g,float b) {
        s.add(new Light(x,0,-1,1,r,g,b,0),0,0,0);
    }
    private static void horizontal(ByteBuffer b,float y,int color,int flags) {
        for(int i=0;i<4;i++) b.putFloat(i==0||i==3?-8:8).putFloat(y).putFloat(i<2?0:-40)
                .putFloat(0).putFloat(0).putInt(color).putInt(flags);
    }
    static void selfBox(ByteBuffer b,float r,int color,int flags) {
        float[][] faces={
            {-r,-r,-r, r,-r,-r, r,r,-r, -r,r,-r},
            {-r,-r, r, r,-r, r, r,r, r, -r,r, r},
            {-r,-r,-r,-r,-r, r,-r,r, r, -r,r,-r},
            { r,-r,-r, r,-r, r, r,r, r,  r,r,-r},
            {-r,-r,-r, r,-r,-r, r,-r, r,-r,-r, r},
            {-r, r,-r, r, r,-r, r, r, r,-r, r, r}
        };
        for(var f:faces) for(int i=0;i<4;i++)
            b.putFloat(f[i*3]).putFloat(f[i*3+1]).putFloat(f[i*3+2])
             .putFloat(0).putFloat(0).putInt(color).putInt(flags);
    }
    static int mesh(Frame frame,int index) {
        selfCount=0;
        if(index>=RANGE_FIRST) {
            // Only the source can illuminate this receiver, fifty blocks from the camera.
            var scene=frame.sceneUpload.mapped;
            scene.putFloat(108,0).putFloat(140,0).putInt(Frame.PATH_DEPTH_OFFSET,1).putInt(Frame.FLAGS_OFFSET,2|(1<<8));
            shadows(scene,67,0);
            var shot=Range.values()[index-RANGE_FIRST];
            var dst=frame.dynamicUpload.mapped.clear();
            quad(dst,-5,5,shot==Range.BLOCKED?-12:-50,-1,shot==Range.BRIGHT?(15<<EMISSION)|(23<<12):0);
            if(!shot.torch())return 1;
            // At z=-30 this red 2x2 texel tip is 2/3 px wide. Only the
            // half-pixel shift puts a primary sample inside it.
            float shift=shot.shift();
            for(int i=0;i<4;i++)
                dst.putFloat(shift+(i==0||i==3?-.0625f:.0625f)).putFloat(shift+(i<2?-.0625f:.0625f))
                        .putFloat(-30).putFloat(0).putFloat(0).putInt(0xff0000ff)
                        .putInt(CUTOUT|TORCH|(14<<EMISSION)|(7<<12));
            return 2;
        }
        if(index>=CAVE_FIRST)return CaveProbe.mesh(frame,index-CAVE_FIRST);
        if(index>=OWNER_FIRST) {
            var scene=frame.sceneUpload.mapped;
            scene.putFloat(108,0).putFloat(140,0).putInt(164,1).putInt(168,1<<8);
            shadows(scene,0,0);
            var lights=new LightSet();
            lights.add(new Light(15.5f,15.5f,15.5f,1,1,0,0,0),-14.5f,-15.5f,-16.5f,0);
            lights.write(scene);
            var dst=frame.dynamicUpload.mapped.clear();
            quad(dst,-5,5,-3,-1,0);
            int step=index-OWNER_FIRST;
            int cell=step<2 ? 4095 : step==2 ? 3 : 21;
            quad(dst,.72f,1.13f,-1.15f,-1,(step==1?CUTOUT:0)|(15<<EMISSION)|(cell<<12));
            return 2;
        }
        if(index>=GLASS_FIRST)return GlassProbe.mesh(frame,index-GLASS_FIRST);
        if(index>=FILL_FIRST)return FillProbe.mesh(frame,index-FILL_FIRST);
        ByteBuffer scene=frame.sceneUpload.mapped;
        scene.putFloat(108,0).putFloat(140,0).putInt(164,1).putInt(168,1<<8);
        var dst=frame.dynamicUpload.mapped.clear();
        var lights=new LightSet();
        if(index>=49 && index<SOLID_WALL) {
            // A black box isolates the diffuse daylight term from the sky, the
            // sun and emitters. Both triangles share the same left/right ramp.
            scene.putFloat(112,0).putFloat(116,index==50?-1:1).putFloat(120,0)
                    .putFloat(124,1).putFloat(140,index==52?0:1);
            scene.putInt(164,index==51?1:2).putInt(168,4<<8);
            shadows(scene,0,0);
            quad(dst,-3,3,-2,0xff909090,index==54?DYNAMIC:0);
            if(index<53) for(int i=1;i<=2;i++)dst.putInt(i*STRIDE+24,240<<12);
            selfBox(dst,6,index==55?0xff999999:0xff000000,index==55?210<<12:0);
        } else if((index>=46 && index<49) || index==DECK || index==OTHER_BOAT) {
            // Look straight down. A black shoe surrounds the diffuse origin on the
            // floor. The same geometry as world geometry must still be opaque.
            scene.putFloat(20,0).putFloat(24,-1).putFloat(36,-1).putFloat(40,0);
            scene.putFloat(112,0).putFloat(116,1).putFloat(120,0).putFloat(124,1).putFloat(140,1);
            scene.putInt(164,2).putInt(168,4<<8);
            shadows(scene,0,0);
            boolean deck=index==DECK || index==OTHER_BOAT;
            int board=DYNAMIC|CUTOUT|WATER_BODY|(index==DECK?RIDDEN_BOAT:0);
            horizontal(dst,-1.62f,-1,deck?board:0);
            for(int i=0;i<4;i++) dst.putFloat(i*STRIDE+8,i<2?8:-8);
            if(index==47) selfBox(dst,4,0xff000000,0);
            int floor=dst.position()/QUAD;
            // The hidden shoe ends just above the board. The light ray
            // starts outside the leg, so back-face rejection alone cannot help.
            selfBox(dst,.22f,0xff000000,deck?DYNAMIC|CUTOUT|WATER_BODY:DYNAMIC);
            for(int v=floor*QUAD;v<dst.position();v+=STRIDE)
                dst.putFloat(v+4,dst.getFloat(v+4)-(deck?1.39f:1.4f));
            selfCount=index==48?0:6;
            lights.write(scene);
            return dst.position()/QUAD-selfCount;
        } else if(index<=3) {
            quad(dst,-5,5,-3,-1,0);
            light(lights,1,1,0,0);
            light(lights,-1,0,1,0);
            light(lights,0,0,0,1);
            if(index==1 || index==2) quad(dst,.3f,.7f,-2,-1,CUTOUT|DYNAMIC|(index==1?PARTICLE:0));
            if(index==3) {
                lights.reset();
                // The source belongs to the local cell (1,0,0), translated with the BLAS.
                lights.add(new Light(1.5f,.5f,.5f,1,1,0,0,0),-.5f,-.5f,-1.5f,0);
                quad(dst,.82f,1.2f,-1.15f,-1,(15<<EMISSION)|(1<<12));
            }
        } else if(opaqueQuads(index)>0) {
            if(index!=SOLID_WALL) scene.putInt(Frame.EFFECTS,scene.getInt(Frame.EFFECTS)|Frame.SPECTATOR);
            if(index==SPECTATOR_SHADOW) {
                // The same back face still occludes the sunlight hitting the far wall.
                scene.putFloat(112,0).putFloat(116,.45f).putFloat(120,.89303f).putFloat(140,1);
                shadows(scene,0,0);
                quad(dst,.42f,-.42f,-1,-1,0);
                quad(dst,-5,5,-3,-1,0);
            } else {
                // Camera inside stone. Reversed near wall, front-facing far
                // wall and two reversed, double-sided surfaces between them.
                int glow=10<<EMISSION;
                quad(dst,1.3f,-1.3f,-1,0xff0000ff,glow);
                quad(dst,-5,5,-3,0xff00ff00,glow);
                quad(dst,-.6f,-1.8f,-2,0xffff0000,glow|DYNAMIC|CUTOUT);
                quad(dst,1.8f,.6f,-2,0xffff0000,glow|CUTOUT);
            }
        } else if(index==45) {
            // Equally lit swatches. Overlay RGB is applied after tint, before linearization.
            int base=CUTOUT|(6<<EMISSION), model=base|DYNAMIC|WATER_BODY|(63<<TEXTURE);
            quad(dst,-3,-1.6f,-2,0xff606060,model);
            quad(dst,-1.6f,-.8f,-2,0xff606060,model|RED_OVERLAY);
            quad(dst,-.8f,0,-2,0xff606060,model|(6<<OVERLAY));
            quad(dst,0,.8f,-2,0xff606060,model|(15<<OVERLAY));
            quad(dst,.8f,1.6f,-2,0xff606060,base|RED_OVERLAY); // terrain light cell
            quad(dst,1.6f,3,-2,0x00606060,model|RED_OVERLAY);
            quad(dst,-5,5,-3,0xff000000,0);
        } else if(index==41) {
            // Self-player head around eye: invisible to primary camera ray on the left,
            // reflected in the metal mirror on the right.
            quad(dst,-5,0,-3,0xff000000,0);
            quad(dst,0,5,-2,-1,METAL);
            selfBox(dst,.25f,0xff0000ff,DYNAMIC|(12<<EMISSION));
            selfCount=6;
            lights.write(scene);
            return 2;
        } else if(index==42) {
            // Sun behind player casts a first-person self shadow onto the wall ahead.
            scene.putFloat(112,0).putFloat(116,.05f).putFloat(120,.99875f).putFloat(124,1).putFloat(140,1);
            shadows(scene,0,0);
            quad(dst,-5,5,-3,-1,0);
            selfBox(dst,.25f,-1,DYNAMIC);
            selfCount=6;
            lights.write(scene);
            return 1;
        } else if(index==43) {
            // Foreground first-person hand sits inside the player's head box and must not be
            // shadowed by the self-player BLAS.
            scene.putFloat(112,0).putFloat(116,.05f).putFloat(120,.99875f).putFloat(124,1).putFloat(140,1);
            shadows(scene,0,0);
            quad(dst,-5,5,-4,0xff000000,0);
            selfBox(dst,.25f,-1,DYNAMIC);
            selfCount=6;
            quad(dst,-1,1,-.5f,-1,DYNAMIC|HAND);
            lights.write(scene);
            return 1;
        } else if(index==44) {
            // Green held light inside the head box shines out, while a red world light behind
            // the player casts a first-person shadow onto the center of the wall.
            shadows(scene,0,0);
            quad(dst,-5,5,-3,-1,0);
            selfBox(dst,.25f,-1,DYNAMIC);
            selfCount=6;
            lights.add(new Light(0,0,-.18f,4,0,1,0,0),0,0,0);
            lights.add(new Light(0,0,1.5f,8,1,0,0,0),0,0,0,0);
            lights.write(scene);
            return 1;
        } else if(index>=39) {
            scene.putFloat(176,.48f).putFloat(180,-.49f);
            quad(dst,-5,5,-.1f,0xffff0000,12<<EMISSION);
            quad(dst,-.42f,-.22f,-.5f,0xff00ff00,DYNAMIC|HAND|(12<<EMISSION));
            quad(dst,.22f,.42f,-.5f,0xff0000ff,DYNAMIC|HAND|(12<<EMISSION));
            for(int q=1;q<=2;q++) for(int i=0;i<4;i++)
                dst.putFloat(q*QUAD+i*STRIDE+4,i<2?-.27f:-.13f);
            return 1;
        } else if(index<=6) {
            int hand=DYNAMIC|HAND;
            quad(dst,-5,5,-.1f,index==4?0xffff0000:0xff808080,12<<EMISSION);
            if(index==4) quad(dst,-1,1,-.5f,0xff0000ff,hand|(12<<EMISSION));
            else {
                if(index==6) scene.putInt(168,(1<<16)|(1<<8));
                int glass=hand|Geometry.glass("block/red_stained_glass");
                quad(dst,-1,1,-.5f,0x99ffffff,glass);
                quad(dst,-1,1,-.7f,0x99ffffff,glass);
            }
            return 1;
        } else if(index<=10) {
            shadows(scene,new int[]{0,33,67,100}[index-7],0);
            quad(dst,-5,5,-3,-1,0);
            light(lights,1,1,1,1);
            quad(dst,.5f,1.5f,-2,-1,CUTOUT);
        } else if(index<=13) {
            // The mirror faces the eye. A red wall moves to the limit of the reflected ray.
            scene.putFloat(44,32).putFloat(128,.8f).putFloat(132,.8f).putFloat(136,.8f);
            quad(dst,-5,5,-2,-1,METAL);
            quad(dst,-5,5,index==11?4:index==12?24:27.95f,0xff0000ff,10<<EMISSION);
        } else if(index<=17 || index==25) {
            // A dark shore and its reflection stay distinct from open water up to the ray limit.
            scene.putFloat(44,32).putFloat(128,.8f).putFloat(132,.8f).putFloat(136,.8f);
            horizontal(dst,-.65f,-1,WATER|GLASS);
            horizontal(dst,-1.3f,0xff000000,0);
            if(index>14) quad(dst,-5,5,index==15?-18:index==16?-27:index==25?-29:-31.8f,0xff000000,0);
        } else if(index==26 || index==27) {
            // The nearer face is shadowed, but the visible receiver just to
            // its left is fully lit. Filtering across this depth step leaks light.
            quad(dst,-5,5,-3,0xff808080,0);
            quad(dst,0,5,-2,0xff808080,0);
            quad(dst,-1.05f,-.35f,-1,-1,0);
            scene.putFloat(112,-.6f).putFloat(116,.35f).putFloat(120,.8f).putFloat(140,1);
            shadows(scene,100,index==27?100:0);
        } else {
            // A vertical edge casts a shadow onto the receiver at x=0. The occluder
            // is outside the measured columns in camera space.
            quad(dst,-5,5,-3,0xff808080,0);
            quad(dst,1.5f,6,-1,-1,0);
            float side=index==24?-1:1;
            scene.putFloat(112,.6f*side).putFloat(116,.35f*side).putFloat(120,.8f*side).putFloat(140,1);
            int width=index==18 || (index>=28 && index<=33)?0:index==20?33:index==21?67:100;
            shadows(scene,width,index>=34?(index-34)*25:index>=28?(index-28)*20:index<=19?0:100);
            scene.putInt(168,1<<8 | (index==23?2:0));
        }
        lights.write(scene);
        return dst.position()/QUAD;
    }
    static void rangeLights(Frame frame,View view,int f) {
        if(f<RANGE_FIRST)return;
        var scene=frame.sceneUpload.mapped;
        var shot=Range.values()[f-RANGE_FIRST];
        if(shot.torch()) {
            var coverage=new TorchCoverage();
            coverage.begin(view,120);
            int cell=shot==Range.OTHER_CELL?8:7;
            var wick=new FireVolume(shot.shift(),shot.shift()+.166f,-30,FireVolume.TORCH_RADIUS,.18f,
                    FireVolume.TORCH_RADIUS,WICK|(14<<EMISSION)|(cell<<12));
            coverage.section(java.util.List.of(wick),0,0,0,0);
            frame.torchOffset=(scene.position()-Frame.HEADER)/16;
            frame.torchCount=coverage.append(scene);
            // Simulate a view between two hands whose combined bounds cover the torch.
            if(shot==Range.GAP)scene.putInt(Frame.VIEW_BYTES-16,384<<16).putInt(Frame.VIEW_BYTES-12,216<<16);
            return;
        }
        var lights=new LightSet();
        // Face the near lights away from the wall. They activate deferred shading
        // or fill the camera's light list without contributing to the measured pixel.
        int count=shot==Range.CROWDED ? Frame.LIGHTS+8 : shot==Range.DENSE ? 8 : 0;
        for(int i=0;i<count;i++)
            lights.add(new Light(i%9-4,i/9-4,2,1,0,1,0,1<<5),0,0,0);
        if(shot!=Range.OFF) {
            // The wall and the lamp straddle z=-48. Moving the lamp another
            // fourteen blocks toward the camera puts the wall outside its reach.
            float z=shot==Range.OUTSIDE ? -33.5f : -47.5f;
            lights.add(new Light(.5f,.5f,.5f,4,1,0,0,0),-.5f,-.5f,z-.5f,0);
        }
        lights.write(scene);
        lights.append(scene);
        if(shot==Range.DENSE)check(scene.getInt(Frame.VIEW_BYTES-8)!=0,"Missing deferred light coverage");
    }
    private static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    static void pixels(ByteBuffer b,int f) {
        if(f>=RANGE_FIRST) {
            var shot=Range.values()[f-RANGE_FIRST];
            int center=b.getInt(4*(108*384+192)),r=center&255,g=center>>8&255;
            System.out.printf("Distant lamp %s | red %d green %d%n",shot,r,g);
            if(shot.torch()) {
                int adjacent=b.getInt(4*(108*384+191))&255;
                switch(shot) {
                    case GAP -> check(r>40 && adjacent>40,"Subpixel torch missed between two rays");
                    case CENTER -> check(r>40 && adjacent<5,"Centred torch missing or halo outside its footprint");
                    case OTHER_CELL, BLOCKED -> check(r<5 && adjacent<5,"Torch leaked through occluder or owner mismatch");
                    case BRIGHT -> check(r>g+10 && g>15,"Lost silhouette or background emitter");
                    default -> throw new AssertionError(shot);
                }
                return;
            }
            boolean dark=shot==Range.OFF || shot==Range.OUTSIDE;
            check((dark ? r<5 : r>80) && g<5,"Distant lamp "+shot+" lost or leaked light");
            return;
        }
        if(f>=CAVE_FIRST){CaveProbe.pixels(b,f-CAVE_FIRST);return;}
        if(f>=OWNER_FIRST) {
            int lit=b.getInt(4*(108*384+192))&255;
            System.out.printf("Point owner %d | center %d%n",f-OWNER_FIRST,lit);
            check(f<OWNER_FIRST+2 ? lit>80 : lit<5,"Point light lost owner or leaked through blocker");
            return;
        }
        if(f>=GLASS_FIRST) {
            GlassProbe.pixels(b,f-GLASS_FIRST);
            return;
        }
        if(f>=FILL_FIRST){FillProbe.pixels(b,f-FILL_FIRST);return;}
        int center=b.getInt(4*(108*384+192));
        int r=center&255,g=center>>8&255,blue=center>>16&255;
        System.out.printf("Lighting probe %d | RGB %d %d %d%n",f,r,g,blue);
        switch(f) {
            case 49 -> {
                var row=b.slice(108*384*4,384*4).order(b.order()).asIntBuffer();
                int left=row.get(32)&255, right=row.get(352)&255;
                System.out.printf("  Skylight ramp | %d %d %d%n",left,r,right);
                check(left>0 && r>left+5 && right>r+4 && r>g && g>blue,"Diffuse daylight ramp");
                for(int x=32;x<352;x++)
                    check(Math.abs((row.get(x)&255)-(row.get(x+1)&255))<4,"Skylight discontinuity");
            }
            case 50,51,52,53,54 -> check(r<3 && g<3 && blue<3,"Unexpected daylight in control "+f);
            case 55 -> check(r>20 && r<240 && r>blue,"Missing or excessive daylight reflected from nearby surfaces");
            case 46,47,48,DECK,OTHER_BOAT -> {
                int outside=b.getInt(4*(108*384+60))&255;
                System.out.printf("  Foot contact | center=%d outside=%d%n",r,outside);
                if(f==46) check(r>40 && r+25<outside,"Missing indirect light or direct shadow under feet");
                if(f==47) check(r<3 && outside<3,"Brightened a sealed room under the player");
                if(f==48) check(r<3 && outside>120,"Ignored a visible world entity");
                if(f==DECK) check(r>40 && r+25<outside,"Rider occluded the deck bounce or lost its sun shadow");
                if(f==OTHER_BOAT) check(r<15 && outside>120,"Rider mask leaked to another boat");
            }
            case SOLID_WALL -> check(r>150 && g<15,"Ordinary camera saw through stone");
            case SPECTATOR -> {
                check(g>150 && r<15,"Spectator saw the outside of the cave wall");
                for(int x:new int[]{96,288})
                    check((b.getInt(4*(108*384+x))>>16&255)>150,"Spectator culled a double-sided surface");
            }
            case SPECTATOR_SHADOW -> {
                int side=b.getInt(4*(108*384+32))&255;
                check(r<5 && side>150,"Spectator culling changed the wall's shadow");
            }
            case 45 -> {
                var row=b.slice(108*384*4,384*4).order(b.order()).asIntBuffer();
                int normal=row.get(32), hurt=row.get(96), partial=row.get(160), white=row.get(224);
                System.out.printf("  Entity overlay ABGR normal=%08x hurt=%08x partial=%08x white=%08x terrain=%08x%n",
                        normal,hurt,partial,white,row.get(288));
                check((hurt&255)>(normal&255)+25 && (hurt>>8&255)<(normal>>8&255)-15,"Hurt overlay");
                for(int shift=0;shift<24;shift+=8) {
                    int before=normal>>shift&255, mid=partial>>shift&255, after=white>>shift&255;
                    check(mid>before+25 && after>mid+25,"White flash progress");
                    // Display dithering may round identical inputs to adjacent levels.
                    check(Math.abs((row.get(288)>>shift&255)-before)<=1,"Terrain light cell interpreted as an overlay");
                }
                check((row.get(352)&0xffffff)==0,"Overlay filled a transparent texel");
            }
            case 41 -> {
                int left=b.getInt(4*(108*384+96)), mirror=b.getInt(4*(108*384+196)), edge=b.getInt(4*(108*384+288));
                int lr=left&255, lg=left>>8&255, lb=left>>16&255;
                int mr=mirror&255, mb=mirror>>16&255, er=edge&255;
                System.out.printf("  Self mirror | left=%d,%d,%d mirrorR=%d mirrorB=%d farMirrorR=%d%n",lr,lg,lb,mr,mb,er);
                check(lr<5 && lg<5 && lb<5,"Self body blocked first-person primary ray");
                check(mr>120 && mr>mb+80,"Self body missing from first-person mirror reflection");
                check(er<80,"Mirror reflection leaked outside self body");
            }
            case 42 -> {
                int lit=b.getInt(4*(108*384+32))&255;
                System.out.printf("  Self sun shadow | center=%d side=%d%n",r,lit);
                check(r<5,"Missing first-person player sun shadow");
                check(lit>150,"Self shadow covered unoccluded wall");
            }
            case 43 -> {
                System.out.printf("  Foreground hand inside self head | center=%d%n",r);
                check(r>150,"Self body shadowed first-person hand");
            }
            case 44 -> {
                int side=b.getInt(4*(108*384+32));
                int sr=side&255, sg=side>>8&255;
                System.out.printf("  Self local lights | centerR=%d centerG=%d sideR=%d sideG=%d%n",r,g,sr,sg);
                check(g>60,"Self body trapped first-person held light");
                check(r<5,"External block light was not shadowed by self body");
                check(sr>30 && sg>30,"External or held light missing outside self shadow");
            }
            case 39,40 -> {
                int green=b.getInt(4*(50*384+92))>>>8&255,red=b.getInt(4*(50*384+292))&255;
                check(green>200 && red>200 && blue>200,"Cropped hands behind a wall");
                for(int i=0;i<fullHands.length;i++) {
                    if(f==39) fullHands[i]=b.getInt(i*4);
                    else check(fullHands[i]==b.getInt(i*4),"Hand bounds changed rendered pixels");
                }
            }
            case 0 -> { check(Math.min(r,Math.min(g,blue))>80,"Missing third source"); base=center; }
            case 1 -> check(center==base,"Particle shadow");
            case 2 -> check(r<5 && g>80 && blue>80,"Real blocker should affect red only");
            case 3 -> check(r>80,"Blocked by emitter shell");
            case 4 -> check(r>200 && blue<5,"Wall covered hand");
            case 5 -> check(r>110 && r>g+25,"Missing dye or wall behind hand glass");
            case 6 -> check(g>110 && Math.abs(g-r)<6,"Texture option ignored");
            case 7,8,9,10 -> {
                int partial=0;
                for(int x=165;x<=215;x++) {
                    int red=b.getInt((108*384+x)*4)&255;
                    if(red>10 && red<100) partial++;
                }
                System.out.println("  Penumbra pixels "+partial);
                if(f==7) check(partial==0,"Hard shadows blurred");
                else check(partial>previousWidth,"Penumbra did not widen");
                previousWidth=partial;
            }
            case 11,12,13 -> check(r>225 && g<4 && blue<4,"Distance tint on mirror reflection");
            case 14,15,16,17,25 -> {
                int shore=b.getInt((114*384+192)*4)&255;
                int water=b.getInt((94*384+192)*4)&255;
                if(f==14) openWater=water;
                System.out.printf("  Shore %d, reflection %d, open water %d%n",shore,water,openWater);
                if(f==14) check(shore>120 && water>100,"Missing open-water background");
                else check(shore<4 && water<5 && openWater-water>100,"Distance tint on shore or reflection");
            }
            case 26,27 -> {
                int left=b.getInt((108*384+191)*4)&255;
                check(left>180 && r<3,"Shadow leaked across depth boundary");
            }
            case 28,29,30,31,32,33 -> {
                System.out.printf("  Sun edge at width 0%% | smoothing %d%% shadow side %d%n",(f-28)*20,r);
                if(f==28) check(r<3,"Unfiltered hard edge");
                else check(r>edgeValue,"Intermediate smoothing not applied");
                edgeValue=r;
            }
            case 34,35,36,37,38 -> {
                int[] edge=new int[32];
                int variation=0;
                for(int x=0;x<edge.length;x++) {
                    edge[x]=b.getInt(4*(108*384+176+x))&255;
                    for(int y=80;y<135;y++) {
                        int v=b.getInt(4*(y*384+176+x))&255;
                        variation=Math.max(variation,Math.abs(edge[x]-v));
                    }
                }
                System.out.printf("  Wide edge | smoothing %d%% variation %d%n",(f-34)*25,variation);
                check(variation<=2,"Visible noise on straight shadow edge");
                if(f>34) check(!java.util.Arrays.equals(prior,edge),"Wide edge ignored smoothing");
                prior=edge;
            }
            case 18,19,20,21,22,23,24 -> {
                int row=108*384;
                // Use the dominant channel of each illuminant to resolve small penumbra steps.
                int shift=f==24?16:0;
                int bright=(b.getInt((row+174)*4)>>>shift)&255;
                int dark=(b.getInt((row+210)*4)>>>shift)&255;
                int last=bright,partial=0,jump=0;
                for(int x=175;x<=210;x++) {
                    int v=(b.getInt((row+x)*4)>>>shift)&255;
                    jump=Math.max(jump,Math.abs(last-v));
                    if(v>dark+3 && v<bright-3) partial++;
                    last=v;
                }
                System.out.printf("  Sun PCF %d | lit=%d dark=%d transition=%d largest step=%d%n",f,bright,dark,partial,jump);
                check(bright>dark+8 && dark<3,"Missing shadow contrast");
                if(f==18) check(partial==0,"PCF affected hard shadows");
                if(f==19) legacyJump=jump;
                if(f>=20 && f<=22) {
                    check(partial>pcfWidth,"PCF width did not increase");
                    pcfWidth=partial;
                }
                if(f==22 || f==23) check(jump<legacyJump && partial==pcfWidth,"PCF steps or denoise dependence");
                if(f==24) check(partial>2,"Moon PCF");
            }
        }
    }
}
