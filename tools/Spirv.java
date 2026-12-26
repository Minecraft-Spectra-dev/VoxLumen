package dev.voxlumen;

import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.HashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static org.lwjgl.util.shaderc.Shaderc.*;

public final class Spirv {
    private static final Pattern INCLUDE=Pattern.compile("(?m)^\\h*#include\\h+\"([\\w.-]+\\.glsl)\"\\h*$");

    public static void main(String[] args) throws Exception {
        Path src = Path.of(args[0]), out = Files.createDirectories(Path.of(args[1]));
        long compiler = shaderc_compiler_initialize(), options = shaderc_compile_options_initialize();
        if (compiler == 0 || options == 0) throw new IllegalStateException("Shaderc unavailable");
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);
            shaderc_compile_options_set_warnings_as_errors(options);
            var headers=new HashMap<String,String>();
            try(var inputs=Files.newDirectoryStream(src,"*.glsl")) {
                for(Path input:inputs)headers.put(input.getFileName().toString(),Files.readString(input));
            }
            var programs=new java.util.ArrayList<Path>();
            try(var inputs=Files.newDirectoryStream(src,"*.comp")) {
                inputs.forEach(programs::add);
            }
            for(Path input:programs.stream().sorted().toList()) {
                String shader=input.getFileName().toString().replaceFirst("\\.comp$","");
                String source=INCLUDE.matcher(Files.readString(input)).replaceAll(match -> {
                    String header=headers.get(match.group(1));
                    if(header==null)throw new IllegalArgumentException(input+" missing "+match.group(1));
                    return Matcher.quoteReplacement(header);
                });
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
