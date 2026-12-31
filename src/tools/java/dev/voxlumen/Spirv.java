package dev.voxlumen;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.util.shaderc.Shaderc.*;

public final class Spirv {
    private static final Pattern INCLUDE=Pattern.compile("(?m)^\\h*#include\\h+\"([\\w.-]+\\.glsl)\"\\h*$");

    private record Shader(String name, String source, String define) {}

    public static void main(String[] args) throws Exception {
        Path src = Path.of(args[0]), out = Files.createDirectories(Path.of(args[1]));
        var headers = new HashMap<String, String>();
        try (var inputs = Files.newDirectoryStream(src, "*.glsl")) {
            for (Path input : inputs) headers.put(input.getFileName().toString(), Files.readString(input));
        }
        var jobs = new ConcurrentLinkedDeque<Shader>();
        try (var inputs = Files.list(src)) {
            for (Path input : inputs.filter(p -> p.toString().endsWith(".comp")).sorted().toList()) {
                String name = input.getFileName().toString().replaceFirst("\\.comp$", "");
                String source = INCLUDE.matcher(Files.readString(input)).replaceAll(match -> {
                    String header = headers.get(match.group(1));
                    if (header == null) throw new IllegalArgumentException(input + " missing " + match.group(1));
                    return Matcher.quoteReplacement(header);
                });
                // Schedule the largest variants first. They share the expanded source.
                if (name.equals("trace")) {
                    jobs.addFirst(new Shader("trace", source, null));
                    jobs.addFirst(new Shader("trace_native", source, "INTEGRATED_NATIVE"));
                    jobs.addFirst(new Shader("trace_orbit", source, "ORBITAL_SKY"));
                    jobs.addLast(new Shader("trace_rr", source, "TRACE_RR"));
                    jobs.addLast(new Shader("trace_layers", source, "TRACE_LAYERS"));
                    jobs.addLast(new Shader("trace_sheltered", source, "SHELTERED"));
                    jobs.addLast(new Shader("trace_mirror", source, "TRACE_MIRROR"));
                } else {
                    jobs.addLast(new Shader(name, source, null));
                    if (name.equals("air_primary"))
                        jobs.addLast(new Shader("air_primary_native", source, "INTEGRATED_NATIVE"));
                    if (name.equals("indirect") || name.equals("shore")) {
                        jobs.addLast(new Shader(name + "_rr", source, "INTEGRATED_RR"));
                        jobs.addLast(new Shader(name + "_native", source, "INTEGRATED_NATIVE"));
                    }
                    if (name.equals("shore"))
                        jobs.addLast(new Shader("shore_dense", source, "BED_FIRST"));
                    if (name.equals("indirect")) {
                        jobs.addLast(new Shader("indirect_open", source, "OPEN_RR"));
                        jobs.addLast(new Shader("indirect_open_dense", source, "DENSE_OPEN_RR"));
                        jobs.addLast(new Shader("indirect_beams", source, "DIFFUSE_BEAMS"));
                        jobs.addLast(new Shader("indirect_gi", source, "RESTIR_GI"));
                    }
                    if (name.equals("indirect") || name.equals("reflection_light"))
                        jobs.addLast(new Shader(name.equals("indirect") ? "indirect_cells" : "reflection_cells",
                                source, "SHADOW_CELLS"));
                    if (name.equals("reflection_light"))
                        jobs.addLast(new Shader("reflection_gather", source, "REFLECTION_GATHER"));
                    if (name.equals("water_volume"))
                        jobs.addLast(new Shader("water_volume_grid", source, "WATER_VOLUME_GRID"));
                    if (name.equals("volumetric"))
                        jobs.addLast(new Shader("volume_sites", source, "VOLUME_SITES"));
                }
            }
        }
        // Each optimizer owns a large native working set. Limit the number of
        // compilers and publish results in stable order only after both succeed.
        var binaries = new TreeMap<String, byte[]>();
        int count = ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os
                && os.getFreeMemorySize() < (6L << 30) ? 1 : 2;
        try (var workers = Executors.newFixedThreadPool(count)) {
            Callable<Map<String, byte[]>> worker = () -> compile(jobs);
            for (var batch : workers.invokeAll(Collections.nCopies(count, worker))) binaries.putAll(batch.get());
        }
        for (var shader : binaries.entrySet()) {
            Files.write(out.resolve(shader.getKey() + ".spv"), shader.getValue());
            System.out.println(shader.getKey() + "  " + shader.getValue().length + " bytes SPIR-V");
        }
    }

    private static Map<String, byte[]> compile(Queue<Shader> jobs) {
        long compiler = shaderc_compiler_initialize();
        if (compiler == 0) throw new IllegalStateException("Shaderc unavailable");
        var binaries = new HashMap<String, byte[]>();
        try {
            for (Shader shader; (shader = jobs.poll()) != null;) {
                long options = shaderc_compile_options_initialize();
                if (options == 0) throw new IllegalStateException("Shaderc options unavailable");
                try {
                    shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
                    shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
                    // Avoid expanding the same material and light queries at each call
                    // site. Leave these large modules for the device compiler to optimize.
                    int optimization = switch (shader.name) {
                        case "trace", "trace_native", "trace_orbit", "trace_rr", "trace_layers", "trace_sheltered", "shore", "shore_rr", "shore_native", "shore_dense" -> shaderc_optimization_level_zero;
                        default -> shaderc_optimization_level_performance;
                    };
                    shaderc_compile_options_set_optimization_level(options, optimization);
                    shaderc_compile_options_set_warnings_as_errors(options);
                    if (shader.define != null) shaderc_compile_options_add_macro_definition(options, shader.define, "1");
                    binaries.put(shader.name, compile(compiler, options, shader.name, shader.source));
                } finally { shaderc_compile_options_release(options); }
            }
            return binaries;
        } catch (RuntimeException | Error e) {
            jobs.clear();
            throw e;
        } finally { shaderc_compiler_release(compiler); }
    }

    private static byte[] compile(long compiler, long options, String shader, String source) {
        ByteBuffer srcBuf = MemoryUtil.memUTF8(source, false);
        ByteBuffer nameBuf = MemoryUtil.memUTF8(shader, true);
        ByteBuffer entryBuf = MemoryUtil.memUTF8("main", true);
        long result;
        try {
            result = shaderc_compile_into_spv(compiler, srcBuf, shaderc_compute_shader, nameBuf, entryBuf, options);
        } finally {
            MemoryUtil.memFree(entryBuf);
            MemoryUtil.memFree(nameBuf);
            MemoryUtil.memFree(srcBuf);
        }
        if (result == 0) throw new IllegalStateException("shaderc returned null");
        try {
            if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
                throw new IllegalStateException(shaderc_result_get_error_message(result));
            ByteBuffer buffer = shaderc_result_get_bytes(result);
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            return bytes;
        } finally { shaderc_result_release(result); }
    }
}
