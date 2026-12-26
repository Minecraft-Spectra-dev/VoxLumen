package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.SplittableRandom;

/** Three independent spectral domains. The domains wrap, their combination does not visibly tile. */
final class WindSpectrum {
    static final int BANDS=3, MAX_WAVES=28, RES=192;
    static final int ORIGIN_BYTES=BANDS*16, BYTES=ORIGIN_BYTES*(1+MAX_WAVES);
    private static final double TAU=2*Math.PI;
    private static final double[] PERIOD={117.31,23.97,4.381};
    private static final double[] HEIGHT={.049,.0092,.00093};
    private record Harmonic(double x,double z,double phase,double amplitude) {}
    private static final Harmonic[][] waves=new Harmonic[BANDS][MAX_WAVES];
    private static final double[][] gain=new double[BANDS][3];

    static int count(int detail) {return 12+8*detail;}
    static {
        var random=new SplittableRandom(0xb7235493L);
        for(int band=0;band<BANDS;band++){
            double energy=0;
            for(int i=0;i<MAX_WAVES;i++){
                // Interleave wavelengths so all three detail levels retain both swell and chop.
                double u=((i*11%MAX_WAVES)+random.nextDouble())/MAX_WAVES;
                double cycles=(band==0?5.5:8.4)*Math.pow(band==0?7.4:5.8,u);
                double angle=(i%5==0?1.94:.44)+random.nextGaussian()*(.19+.31*u+.14*band);
                double kx=TAU*Math.rint(cycles*Math.cos(angle));
                double kz=TAU*Math.rint(cycles*Math.sin(angle));
                double amplitude=(.58+.66*random.nextDouble())*Math.exp(-1.85*Math.abs(u-.36))*(i%5==0?.63:1);
                waves[band][i]=new Harmonic(kx,kz,TAU*random.nextDouble(),amplitude);
                energy+=amplitude*amplitude;
                for(int quality=0;quality<3;quality++)
                    if(i+1==count(quality))gain[band][quality]=HEIGHT[band]*Math.sqrt(2/energy);
            }
        }
    }

    /** Upload the wrapped camera coordinates even when the water itself is frozen. */
    static void write(ByteBuffer out,double x,double z,double time,float rain,Config.Water cfg,boolean advance){
        double stretch=cfg.scale()*.01;
        for(int b=0;b<BANDS;b++){
            double span=PERIOD[b]*stretch;
            out.putFloat((float)((x%span)/span)).putFloat((float)((z%span)/span))
               .putFloat((float)(1/span)).putFloat(1+rain*(.43f+.27f*b));
        }
        if(!advance)return;
        for(int b=0;b<BANDS;b++) {
            double span=PERIOD[b]*stretch;
            double amplitude=gain[b][cfg.detail()]*Math.sqrt(stretch);
            for(int i=0;i<MAX_WAVES;i++) {
                Harmonic h=waves[b][i];
                double k=Math.hypot(h.x,h.z)/span;
                double omega=Math.sqrt(9.81*k+.000074*k*k*k);
                out.putFloat((float)h.x).putFloat((float)h.z)
                   .putFloat((float)((h.phase-time*omega)%TAU)).putFloat((float)(h.amplitude*amplitude));
            }
        }
    }
}
