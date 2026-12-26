package dev.voxlumen;

import java.nio.ByteBuffer;
import java.nio.file.*;
import static org.lwjgl.util.shaderc.Shaderc.*;

public final class Spirv {
    public static void main(String[] args) throws Exception {
        Path src = Path.of(args[0]), out = Files.createDirectories(Path.of(args[1]));
        long compiler = shaderc_compiler_initialize(), options = shaderc_compile_options_initialize();
        if (compiler == 0 || options == 0) throw new IllegalStateException("Shaderc unavailable");
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);
            shaderc_compile_options_set_warnings_as_errors(options);
            for (String shader : new String[]{"clouds","trace","local","resolve","upscale","sr_prepare","sr_finish"}) {
                String source = Files.readString(src.resolve(shader + ".comp"))
                    .replace("#include \"common.glsl\"", Files.readString(src.resolve("common.glsl")))
                    .replace("#include \"atmosphere.glsl\"", Files.readString(src.resolve("atmosphere.glsl")))
                    .replace("#include \"hit.glsl\"", Files.readString(src.resolve("hit.glsl")))
                    .replace("#include \"local_light.glsl\"", Files.readString(src.resolve("local_light.glsl")))
                    .replace("#include \"water.glsl\"", Files.readString(src.resolve("water.glsl")))
                    .replace("#include \"cloud_density.glsl\"", Files.readString(src.resolve("cloud_density.glsl")))
                    .replace("#include \"display.glsl\"", Files.readString(src.resolve("display.glsl")));
                long result = shaderc_compile_into_spv(compiler, source, shaderc_compute_shader, shader, "main", options);
                if (result == 0) throw new IllegalStateException("shaderc returned null");
                try {
                    if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
                        throw new IllegalStateException(shaderc_result_get_error_message(result));
                    ByteBuffer buffer = shaderc_result_get_bytes(result);
                    byte[] bytes = new byte[buffer.remaining()];
                    buffer.get(bytes);
                    Files.write(out.resolve(shader + ".spv"), bytes);
                    System.out.println(shader + "  " + bytes.length + " bytes SPIR-V");
                } finally { shaderc_result_release(result); }
            }
        } finally {
            shaderc_compile_options_release(options);
            shaderc_compiler_release(compiler);
        }
    }
}
