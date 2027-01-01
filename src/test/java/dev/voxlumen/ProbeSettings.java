package dev.voxlumen;

import java.util.Properties;

/** Stable lighting, geometry and grading for pixel comparisons, independent of the player's preset. */
final class ProbeSettings {
    private ProbeSettings() {}

    static Properties baseline() {
        var p = new Properties();
        p.setProperty("samples","1");
        p.setProperty("frameGen","OFF");
        p.setProperty("reflex","ON");
        p.setProperty("shadowBlurStrength","100");
        p.setProperty("celestialTilt","0");
        p.setProperty("volumetricFire","true");
        p.setProperty("enhancedLava","true");
        p.setProperty("volumeQuality","1");
        p.setProperty("volumeDensity","100");
        p.setProperty("volumeSun","100");
        p.setProperty("volumeMoon","100");
        p.setProperty("volumeLocal","100");
        p.setProperty("fogMode","0");
        p.setProperty("waveStrength","100");
        p.setProperty("interactionStrength","100");
        p.setProperty("waveScale","100");
        p.setProperty("waveDetail","1");
        p.setProperty("cloudQuality","1");
        p.setProperty("cloudCoverage","55");
        p.setProperty("cloudDensity","100");
        p.setProperty("cloudNoiseDensity","100");
        p.setProperty("cloudHeight","700");
        p.setProperty("cloudThickness","440");
        p.setProperty("cloudShadows","25");
        p.setProperty("highCloudType","0");
        p.setProperty("highCloudCoverage","48");
        p.setProperty("highCloudDensity","45");
        p.setProperty("highCloudGap","1440");
        p.setProperty("highCloudSpeed","140");
        p.setProperty("toneMap","ACES");
        p.setProperty("autoExposure","OFF");
        p.setProperty("exposureTenths","0");
        p.setProperty("contrast","100");
        p.setProperty("saturation","100");
        return p;
    }
}
