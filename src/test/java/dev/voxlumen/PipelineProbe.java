package dev.voxlumen;

import org.lwjgl.vulkan.VkDevice;
import static org.lwjgl.vulkan.VK12.*;
import java.nio.file.*;

/** Background preparation, the file it leaves behind, and a second start from that file. */
final class PipelineProbe {
    private PipelineProbe() {}
    static void run(VkDevice d) throws Exception {
        var file=Path.of("build/gpu-test/pipelines.bin").toAbsolutePath();
        Files.deleteIfExists(file);
        long first=prepare(d,file);
        long bytes=Files.size(file);
        // Quitting without opening a world leaves every pipeline with the worker.
        Pipelines.shutdown();
        if (Pipelines.pending() || Pipelines.prepared()!=0 || Pipelines.takeLayout(d)!=0 || Pipelines.take(d,"trace")!=0) throw new AssertionError("Closed shader owner");
        long second=prepare(d,file);
        long trace=Pipelines.take(d,"trace");
        if (trace==0 || Pipelines.take(d,"trace")!=0 || Pipelines.take(d,"fg_flip")!=0)
            throw new AssertionError("Pipeline ownership was not transferred exactly once");
        vkDestroyPipeline(d,trace,null);
        System.out.println("Pipelines | first "+first+" ms | from file "+second+" ms | "+bytes+" bytes");
    }
    private static long prepare(VkDevice d,Path file) throws Exception {
        long start=System.nanoTime();
        Pipelines.start(d,file);
        Pipelines.await();
        long millis=(System.nanoTime()-start)/1_000_000;
        if (Pipelines.pending() || Pipelines.cache(d)==0) throw new AssertionError("Preparation did not finish");
        if (Pipelines.prepared()!=Pipelines.PROGRAMS.size()) throw new AssertionError("Missing programs: "+Pipelines.prepared());
        if (!Files.isRegularFile(file)) throw new AssertionError("Cache not saved");
        return millis;
    }
}
