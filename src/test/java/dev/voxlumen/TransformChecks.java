package dev.voxlumen;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.service.MixinService;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.util.*;

final class TransformChecks {
    private static void checkSodium(TransformService service) {
        String version="0.9.4+mc26.4";
        if (!RendererPlugin.supportsSodium(version,false,path -> true)
                || RendererPlugin.supportsSodium("0.9.4+mc26.3",false,path -> true)
                || RendererPlugin.supportsSodium("0.9.5+mc26.4",false,path -> true)
                || RendererPlugin.supportsSodium(version,true,path -> true)
                || RendererPlugin.supportsSodium(version,false,path -> !path.endsWith("/CompactChunkVertex.class")))
            throw new AssertionError("Unexpected Sodium version, layout or Iris compatibility");

        String config="voxlumen.sodium.mixins.json";
        Mixins.addConfiguration(config);
        var root=JsonParser.parseReader(new InputStreamReader(service.getResourceAsStream(config))).getAsJsonObject();
        for (var simple:root.getAsJsonArray("client")) {
            String mixin=root.get("package").getAsString()+"."+simple.getAsString();
            if (RendererPlugin.enabled(mixin,false,false) || RendererPlugin.enabled(mixin,true,false)
                    || !RendererPlugin.enabled(mixin,true,true))
                throw new AssertionError("Unexpected optional Sodium hook: "+mixin);
        }
    }

    static int run() throws Exception {
        MixinBootstrap.init();
        var service=(TransformService)MixinService.getService();
        var env=MixinEnvironment.getCurrentEnvironment();
        env.setSide(MixinEnvironment.Side.CLIENT);
        String config="voxlumen.mixins.json";
        var transformer=service.transformer();
        boolean indigo=Boolean.getBoolean("voxlumen.indigoTest");
        if (indigo) {
            Class.forName("com.llamalad7.mixinextras.MixinExtrasBootstrap").getMethod("init").invoke(null);
            Mixins.addConfiguration("indigo-check.mixins.json");
        }
        Mixins.addConfiguration(config);
        checkSodium(service);
        var patched=new HashMap<String,byte[]>();
        int total=0;
        var unsupportedSodium=new ArrayList<String>();
        var root=JsonParser.parseReader(new InputStreamReader(service.getResourceAsStream(config))).getAsJsonObject();
        for (var simple:root.getAsJsonArray("client")) {
            String mixin=root.get("package").getAsString()+"."+simple.getAsString();
            if (!RendererPlugin.enabled(mixin,false,false) || !RendererPlugin.enabled(mixin,true,true))
                throw new AssertionError("Missing renderer hook: "+mixin);
            ClassNode source=service.getClassNode(mixin);
            var annotation=source.invisibleAnnotations.stream().filter(a -> a.desc.endsWith("/Mixin;")).findFirst().orElseThrow();
            String target=null;
            for (int i=0;i<annotation.values.size();i+=2) {
                Object key=annotation.values.get(i);
                if ("value".equals(key) || "targets".equals(key)) {
                    Object obj=((List<?>)annotation.values.get(i+1)).getFirst();
                    target=obj instanceof org.objectweb.asm.Type t ? t.getClassName() : obj.toString();
                }
            }
            if (target==null) throw new AssertionError(mixin);
            if (RendererPlugin.enabled(mixin,true,false)) unsupportedSodium.add(target);
            var original=service.getClassNode(target);
            byte[] input;
            try (var in=service.getResourceAsStream(target.replace('.','/')+".class")) {
                input=in.readAllBytes();
            }
            // The byte-array entry point also runs Mixin's ClassWriter and computes new stack-map frames.
            var output=transformer.transformClassBytes(target,target,input);
            var node=new ClassNode();
            new ClassReader(output).accept(node,0);
            if (target.equals("net.minecraft.client.gui.screens.TitleScreen")) {
                boolean linked=false, installed=false, active=false;
                int lines=0;
                for (MethodNode m:node.methods) for (var insn:m.instructions) {
                    if (m.name.equals("extractRenderState") && insn instanceof MethodInsnNode call &&
                            call.name.contains("vl$sodiumNotice")) linked=true;
                    if (!m.name.contains("vl$sodiumNotice")) continue;
                    if (insn instanceof FieldInsnNode f && f.owner.equals("dev/voxlumen/RendererPlugin")) {
                        if (f.name.equals("SODIUM")) installed=true;
                        if (f.name.equals("SODIUM_ACTIVE")) active=true;
                    }
                    if (insn instanceof MethodInsnNode call && call.name.equals("centeredText")) lines++;
                }
                if (!linked || !installed || !active || lines!=2) throw new AssertionError("Missing conditional Sodium warning");
            }
            if(target.endsWith(".VideoSettingsScreen")) {
                boolean head=false,button=false,open=false;
                for (MethodNode m:node.methods) for(var insn:m.instructions) {
                    if (!(insn instanceof MethodInsnNode call)) continue;
                    if(m.name.equals("addOptions") && call.name.contains("vl$options")) head=true;
                    if(m.name.contains("vl$options") && call.name.equals("addBig")) button=true;
                    if(call.owner.equals("dev/voxlumen/SettingsScreen") && call.name.equals("<init>")) open=true;
                }
                if (!head || !button || !open) throw new AssertionError("Missing video settings entry or action");
            }
            if (target.equals("net.minecraft.client.renderer.GameRenderer")) {
                int guiCalls=0, hudCalls=0, debugCalls=0, rasterWorld=0, traces=0, lightmaps=0;
                boolean fogPassed=false;
                for (MethodNode m:node.methods) for(var insn:m.instructions) {
                    if(insn instanceof MethodInsnNode call &&
                          call.owner.equals("net/minecraft/client/gui/render/GuiRenderer") &&
                          call.name.equals("render") && m.name.equals("render")) guiCalls++;
                    if(insn instanceof MethodInsnNode c && m.name.contains("vl$noRasterLightmap")
                            && c.owner.equals("net/minecraft/client/renderer/Lightmap") && c.name.equals("render")) lightmaps++;
                    if(insn instanceof MethodInsnNode c && m.name.contains("vl$trace") && c.name.equals("draw")
                            && c.owner.equals("dev/voxlumen/PathRenderer") && c.desc.contains("GpuBufferSlice")) fogPassed=true;
                    if(insn instanceof MethodInsnNode c && m.name.equals("renderLevel")) {
                        if(c.name.equals("render3dHud")) hudCalls++;
                        if(c.owner.endsWith("/LevelRenderer") && c.name.equals("render")) rasterWorld++;
                        if(c.name.contains("vl$trace")) traces++;
                    }
                    if(insn instanceof MethodInsnNode c && m.name.equals("render3dHud") &&
                            c.owner.endsWith("/DebugCrosshairRenderer") && c.name.equals("render")) debugCalls++;
                    if(m.name.contains("vl$") && insn instanceof MethodInsnNode call &&
                          call.owner.endsWith("/GuiRenderState") && call.name.equals("reset"))
                        throw new AssertionError("Mod must not discard the vanilla HUD");
                }
                if(lightmaps!=1 || !fogPassed) throw new AssertionError("LOD lighting or fog state missing");
                if(guiCalls!=1 || hudCalls!=1 || debugCalls!=1 || rasterWorld!=0 || traces!=1)
                    throw new AssertionError("Vanilla HUD, debug crosshair or world replacement missing");
                System.out.println("  Vanilla GUI, 3D HUD and debug crosshair preserved. No raster world or HUD reset.");
            }
            int touched=0;
            for (MethodNode method:node.methods) {
                if ((method.access & (Opcodes.ACC_ABSTRACT|Opcodes.ACC_NATIVE))!=0) continue;
                if (method.name.contains("vl$") || method.name.startsWith("handler$") || method.name.startsWith("redirect$")) touched++;
                var verifier=new Analyzer<>(new BasicVerifier());
                verifier.analyzeAndComputeMaxs(node.name,method);
            }
            if (touched==0 && node.interfaces.equals(original.interfaces)) throw new AssertionError("No mixin members: "+target);
            patched.put(target,output);
            total++;
            System.out.println("  transformed + verified  "+target);
        }
        if (!unsupportedSodium.equals(List.of("net.minecraft.client.gui.screens.TitleScreen")))
            throw new AssertionError("Only the title notice may run with unsupported Sodium: "+unsupportedSodium);
        // Load without initialization. This checks JVM stack maps and accessors while keeping
        // device, window, Minecraft bootstrap and game static initializers out of this test.
        var verifyLoader=new ClassLoader(TransformChecks.class.getClassLoader()) {
            @Override protected synchronized Class<?> loadClass(String name,boolean resolve) throws ClassNotFoundException {
                Class<?> loaded=findLoadedClass(name);
                if (loaded!=null) return loaded;
                if (!name.startsWith("net.minecraft.") && !name.startsWith("com.mojang.renderpearl.")
                        && !name.startsWith("com.mojang.blaze3d.") && !name.startsWith("com.mojang.realmsclient.")
                        && !name.startsWith("dev.voxlumen.") && !name.startsWith("net.fabricmc.fabric."))
                    return super.loadClass(name,resolve);
                byte[] bytes=patched.get(name);
                if (bytes==null) try (var in=getResourceAsStream(name.replace('.','/')+".class")) {
                    bytes=in!=null ? in.readAllBytes() : transformer.generateClass(env,name);
                    if (bytes==null) throw new ClassNotFoundException(name);
                } catch(java.io.IOException e) { throw new ClassNotFoundException(name,e); }
                var type=defineClass(name,bytes,0,bytes.length);
                if (resolve) resolveClass(type);
                return type;
            }
        };
        for (var target:patched.keySet()) {
            Class.forName(target,false,verifyLoader).getDeclaredMethods();
        }
        System.out.println("  JVM verification (initialization disabled): "+patched.size());
        Class.forName("dev.voxlumen.EntityFixture",true,verifyLoader).getMethod("run").invoke(null);
        if (indigo) Class.forName("dev.voxlumen.IndigoFixture",true,verifyLoader).getMethod("run").invoke(null);
        return total;
    }
}
