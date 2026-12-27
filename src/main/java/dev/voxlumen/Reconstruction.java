package dev.voxlumen;

import java.util.Locale;

/** Quality presets shared by DLSS SR, DLSS-RR and AMD FSR. Only a user action changes the mode. */
public enum Reconstruction {
    NATIVE(-1, -1, 1, 1, "Native", "Native"),
    DLAA(5, 0, 1, 8, "DLAA", "Native AA"),
    QUALITY(2, 1, 2.0 / 3, 18, "DLSS Quality", "Quality"),
    BALANCED(1, 2, .58, 24, "DLSS Balanced", "Balanced"),
    PERFORMANCE(0, 3, .5, 32, "DLSS Performance", "Performance"),
    ULTRA_PERFORMANCE(3, 4, 1.0 / 3, 72, "DLSS Ultra Performance", "Ultra Performance");

    final int ngx, fsr, phases;
    final double ratio;
    final String label, shortName;

    Reconstruction(int ngx, int fsr, double ratio, int phases, String label, String shortName) {
        this.ngx = ngx;
        this.fsr = fsr;
        this.ratio = ratio;
        this.phases = phases;
        this.label = label;
        this.shortName = shortName;
    }

    String key() { return "voxlumen.mode." + name().toLowerCase(Locale.ROOT); }

    static Reconstruction parse(String s) {
        if (s != null) try { return valueOf(s.strip().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException ignored) {}
        return QUALITY;
    }

    RenderSize estimate(int w, int h) {
        if (w <= 0 || h <= 0) throw new IllegalArgumentException("Empty output");
        return new RenderSize(Math.max(1, (int) Math.round(w * ratio)), Math.max(1, (int) Math.round(h * ratio)));
    }

    float jitter(int frame, int base) {
        return jitter(frame, base, phases);
    }

    float jitter(int frame, int base, int phaseCount) {
        return this == NATIVE || phaseCount <= 1 ? 0f : View.halton(Math.floorMod(frame, phaseCount) + 1, base) - .5f;
    }
}
