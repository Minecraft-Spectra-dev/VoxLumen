package dev.voxlumen;

import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** Keep the display history intact. Only the copy to Minecraft sees the grid. */
final class StageDebug implements AutoCloseable {
    // Indices match stage_debug.comp.
    private static final String[] NAMES = {"final", "raw", "filtered", "primary", "ao", "shadow",
            "response", "normal", "depth", "flags", "contribution", "composite", "rr", "accumulated",
            "volume", "clouds", "water", "scatter", "caustics", "waves", "sky", "waterPath",
            "airLoss", "cloudOpacity", "luminance"};
    private final int width, height;
    private final Gpu.Buffer pixels;
    private Gpu.Buffer labels;
    boolean chinese;

    StageDebug(Gpu gpu, int width, int height, RenderSize input, boolean chinese) {
        this.width = width;
        this.height = height;
        pixels = gpu.buffer(Math.toIntExact(4L * width * height + 4L * input.width() * input.height()),
                Gpu.STORAGE | Gpu.UPLOAD);
        try {
            updateLabels(gpu, chinese);
        } catch (RuntimeException | LinkageError ex) {
            pixels.close();
            throw ex;
        }
    }

    // Each cached tile keeps its AO factors for exactly as long as its other samples.
    long aoAddress() { return pixels.address + 4L * width * height; }

    void updateLabels(Gpu gpu, boolean chinese) {
        // Rasterize once, including in headless runs. Keep just one byte of coverage per texel.
        int size = Math.clamp(Math.round(height / 60f), 12, 36);
        var font = new Font(Font.SANS_SERIF, Font.BOLD, size);
        var names = new String[NAMES.length];
        int stride = 0;
        var metrics = new BufferedImage(1, 1, BufferedImage.TYPE_BYTE_GRAY).createGraphics();
        var fm = metrics.getFontMetrics(font);
        metrics.dispose();
        for (int i = 0; i < names.length; i++) {
            String key = "stage." + NAMES[i];
            String text = SettingsScreen.fallback(key, chinese);
            names[i] = font.canDisplayUpTo(text) < 0 ? text : SettingsScreen.fallback(key, false);
            stride = Math.max(stride, fm.stringWidth(names[i]) + 4);
        }
        stride = (stride + 3) & ~3;
        int rows = fm.getHeight() + 2;
        var atlas = new BufferedImage(stride, rows * names.length, BufferedImage.TYPE_BYTE_GRAY);
        var g = atlas.createGraphics();
        g.setFont(font);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        for (int i = 0; i < names.length; i++)
            g.drawString(names[i], 2, i * rows + 1 + fm.getAscent());
        g.dispose();
        var data = ((DataBufferByte)atlas.getRaster().getDataBuffer()).getData();
        var next = gpu.upload(4 * (2 + names.length) + data.length, Gpu.STORAGE);
        var out = next.mapped.putInt(stride).putInt(rows);
        for (String name : names) out.putInt(fm.stringWidth(name) + 4);
        out.put(data);
        if (labels != null) gpu.later(labels::close);
        labels = next;
        this.chinese = chinese;
    }

    void record(VkCommandBuffer cmd, long set, long layout, long pipeline) {
        try (var s = MemoryStack.stackPush()) {
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, s.longs(set), null);
            vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, s.longs(pixels.address, labels.address));
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            vkCmdDispatch(cmd, Math.ceilDiv(width, 8), Math.ceilDiv(height, 8), 1);
        }
    }

    void copy(VkCommandBuffer cmd, long target) {
        try (var s = MemoryStack.stackPush()) {
            var region = VkBufferImageCopy.calloc(1, s);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.imageExtent().set(width, height, 1);
            vkCmdCopyBufferToImage(cmd, pixels.handle, target, VK_IMAGE_LAYOUT_GENERAL, region);
        }
    }

    @Override public void close() {
        labels.close();
        pixels.close();
    }
}
