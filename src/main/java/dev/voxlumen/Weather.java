package dev.voxlumen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.phys.Vec3;
import java.nio.ByteBuffer;
import java.util.List;

/** Per-extracted-camera state. Never consult live biomes or chunks on the render thread. */
public final class Weather {
    public interface Link { Weather vl$weather(); }

    // Vanilla weatherRadius is 3..10. Align the grid and water clock to the next vec4.
    static final int RADIUS=10, SIDE=2*RADIUS+1, COLUMNS=Frame.WEATHER_OFFSET+32;
    static final int WATER_CLOCK=COLUMNS+SIDE*SIDE*4, END=WATER_CLOCK+12;
    static final int RAIN=1, SNOW=2;
    private float thunder;
    private boolean enabled;
    boolean spectator;
    final SkyOcclusion skyOcclusion=new SkyOcclusion();
    float endFight;
    final Lightning lightning=new Lightning();
    final PuddleMap.Snapshot puddles=new PuddleMap.Snapshot();
    private final int[] impacts=new int[SIDE*SIDE];

    public void extract(ClientLevel level,Vec3 eye,float partial,boolean hideFlash,int viewDistance) {
        var player=Minecraft.getInstance().player;
        skyOcclusion.capture(level,eye);
        spectator=player!=null && player.isSpectator() && level.getBlockState(BlockPos.containing(eye)).isSolidRender();
        endFight=EndSky.extract(level,eye,partial);
        enabled=level.canHaveWeather();
        thunder=enabled ? level.getThunderLevel(partial) : 0;
        Config cfg=Config.current();
        puddles.radius=0;
        if(enabled && level.getRainLevel(partial)>0) {
            ((RainImpacts.Source)level).vl$rainImpacts().capture(impacts,eye);
            int range=Math.min(viewDistance,Math.min(cfg.radius(),cfg.puddleDistance()));
            if(cfg.rainPuddles() && range>0)
                ((PuddleMap.Source)level).vl$puddles().capture(puddles,level,(int)Math.floor(eye.x)>>4,
                        (int)Math.floor(eye.z)>>4,range);
        }
        ((Lightning.Source)level).vl$lightning().extract(lightning,eye,partial,cfg.clouds(),hideFlash);
    }

    void write(ByteBuffer out,WeatherRenderState weather,Vec3 eye,long ticks,float partial,boolean sky) {
        writeColumns(out,weather,eye,ticks,partial,thunder,sky && enabled);
        if(out.getFloat(Frame.WEATHER_OFFSET+12)>0)writeImpacts(out,impacts,partial);
    }

    static void writeImpacts(ByteBuffer out,int[] impacts,float partial) {
        for(int i=0;i<impacts.length;i++)out.putInt(Frame.SPLASHES+4*i,impacts[i]);
        out.putFloat(Frame.SPLASHES+4*impacts.length,partial);
    }

    static void writeColumns(ByteBuffer out,WeatherRenderState weather,Vec3 eye,long ticks,float partial,
                             float thunder,boolean enabled) {
        int start=Frame.WEATHER_OFFSET;
        float rain=enabled ? Math.clamp(weather.intensity,0,1) : 0;
        int radius=rain>0 && !(weather.rainColumns.isEmpty() && weather.snowColumns.isEmpty())
                ? Math.clamp(weather.radius,0,RADIUS) : 0;
        out.putFloat(start,rain).putFloat(start+4,Math.clamp(thunder,0,rain))
           .putFloat(start+8,(Math.floorMod(ticks,20480)+partial)/20f).putFloat(start+12,radius);
        // A sheltered or dry camera can still see rain-exposed terrain in the distance.
        int x=(int)Math.floor(eye.x),y=(int)Math.floor(eye.y),z=(int)Math.floor(eye.z);
        out.putInt(start+16,x).putInt(start+20,z).putFloat(start+24,(float)(eye.x-x)).putFloat(start+28,(float)(eye.z-z));
        if(radius==0) return;
        for(int i=COLUMNS;i<END;i+=8) out.putLong(i,0);
        // Minecraft already clips these by MOTION_BLOCKING, tests chunk presence and queries
        // biome precipitation at camera altitude. Keep each column independent, even at borders.
        put(out,weather.rainColumns,x,y,z,radius,RAIN);
        put(out,weather.snowColumns,x,y,z,radius,SNOW);
    }

    private static void put(ByteBuffer out,List<ColumnInstance> columns,int x,int y,int z,int radius,int kind) {
        for(var c:columns) {
            int dx=c.x()-x,dz=c.z()-z;
            if(dx < -radius || dx>radius || dz < -radius || dz>radius) continue;
            int lo=Math.max(-radius,c.bottomY()-y),hi=Math.min(radius,c.topY()-y);
            if(lo>=hi) continue;
            int index=(dz+RADIUS)*SIDE+dx+RADIUS;
            int light=LightCoordsUtil.block(c.lightCoords()) | LightCoordsUtil.sky(c.lightCoords())<<4;
            out.putInt(COLUMNS+index*4,kind | light<<8 | (lo&255)<<16 | hi<<24);
        }
    }
}
