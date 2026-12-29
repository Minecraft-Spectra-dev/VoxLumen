package dev.voxlumen;

import java.util.Arrays;
import java.util.Locale;

/** NGX model hints, independent of the input resolution selected by Reconstruction. */
public enum DlssPreset {
    AUTO(0), J(10), K(11), L(12), M(13), D(4), E(5), F(6);

    final int ngx;

    DlssPreset(int ngx) {
        this.ngx = ngx;
    }

    public boolean supports(Upscaler.Backend backend) {
        return switch (this) {
            case AUTO -> backend == Upscaler.Backend.DLSS || backend == Upscaler.Backend.DLSS_RR;
            case J, K, L, M -> backend == Upscaler.Backend.DLSS;
            case D, E, F -> backend == Upscaler.Backend.DLSS_RR;
        };
    }

    public static DlssPreset[] choices(Upscaler.Backend backend) {
        return Arrays.stream(values()).filter(p -> p.supports(backend)).toArray(DlssPreset[]::new);
    }

    public String key() {
        return "voxlumen.dlss_preset." + name().toLowerCase(Locale.ROOT);
    }
}
