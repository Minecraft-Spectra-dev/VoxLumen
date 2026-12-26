package dev.voxlumen;

import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import org.objectweb.asm.tree.*;
import java.util.*;
import java.io.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Test-only loader for our own command recorder. Replace the device constructor and route all
 * static Vulkan commands to a CPU test double before defining the classes. Nothing is written
 * back, and neither this loader nor its implementations are included in the Fabric jar.
 */
public final class MockRecorder extends ClassLoader {
    private MockRecorder() { super(MockRecorder.class.getClassLoader()); }
    static void run() throws Exception {
        var loader=new MockRecorder();
        var dry=Class.forName("dev.voxlumen.MockFrame",true,loader);
        dry.getMethod("exercise").invoke(null);
    }
    @Override protected synchronized Class<?> loadClass(String name,boolean resolve) throws ClassNotFoundException {
        if (!name.startsWith("dev.voxlumen.") || name.startsWith("dev.voxlumen.MockVk") || name.equals(getClass().getName()))
            return super.loadClass(name,resolve);
        var known=findLoadedClass(name);
        if (known!=null) return known;
        try (var in=getResourceAsStream(name.replace('.','/')+".class")) {
            if (in==null) throw new ClassNotFoundException(name);
            var node=new ClassNode();
            new ClassReader(in).accept(node,0);
            List<MethodNode> bridges=new ArrayList<>();
            for (var method:node.methods) {
                if (node.name.equals("dev/voxlumen/Gpu") && method.name.equals("<init>")) {
                    constructor(method);
                    continue;
                }
                for (var instruction:method.instructions) {
                    if (!(instruction instanceof MethodInsnNode call)) continue;
                    boolean nativeCall=call.owner.startsWith("org/lwjgl/vulkan/") && call.name.startsWith("vk");
                    boolean encoder=call.owner.equals("com/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder");
                    if (!nativeCall && !encoder) continue;
                    String descriptor=call.desc;
                    if (call.getOpcode()!=INVOKESTATIC) descriptor="(L"+call.owner+";"+descriptor.substring(1);
                    var stub=new MethodNode(ACC_PRIVATE|ACC_STATIC,"mock$"+bridges.size(),descriptor,null,null);
                    var adapter=new GeneratorAdapter(stub,stub.access,stub.name,stub.desc);
                    adapter.push(call.name);
                    adapter.loadArgArray();
                    adapter.invokeStatic(Type.getType(MockVk.class),new Method("observe","(Ljava/lang/String;[Ljava/lang/Object;)J"));
                    var ret=Type.getReturnType(descriptor);
                    if (ret.equals(Type.VOID_TYPE)) adapter.pop2();
                    else if (ret.equals(Type.INT_TYPE)) adapter.cast(Type.LONG_TYPE,Type.INT_TYPE);
                    else if (!ret.equals(Type.LONG_TYPE)) throw new AssertionError("Unexpected API "+call.name);
                    adapter.returnValue();
                    adapter.endMethod();
                    bridges.add(stub);
                    call.setOpcode(INVOKESTATIC);
                    call.owner=node.name; call.name=stub.name; call.desc=descriptor; call.itf=false;
                }
            }
            node.methods.addAll(bridges);
            var writer=new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            byte[] bytes=writer.toByteArray();
            var type=defineClass(name,bytes,0,bytes.length);
            if (resolve) resolveClass(type);
            return type;
        } catch (IOException e) { throw new ClassNotFoundException(name,e); }
    }
    private static void constructor(MethodNode ctor) {
        ctor.instructions.clear();
        ctor.tryCatchBlocks.clear();
        ctor.localVariables=null;
        ctor.visibleLocalVariableAnnotations=null;
        ctor.invisibleLocalVariableAnnotations=null;
        var a=new GeneratorAdapter(ctor,ctor.access,ctor.name,ctor.desc);
        a.loadThis();
        a.invokeConstructor(Type.getType(Object.class),new Method("<init>","()V"));
        Type gpu=Type.getObjectType("dev/voxlumen/Gpu");
        a.loadThis(); a.push(256); a.putField(gpu,"scratchAlignment",Type.INT_TYPE);
        a.loadThis(); a.push(1<<27); a.putField(gpu,"maxStorage",Type.INT_TYPE);
        a.loadThis(); a.push(64); a.putField(gpu,"timeBits",Type.INT_TYPE);
        a.loadThis(); a.push(1f); a.putField(gpu,"nsPerTick",Type.FLOAT_TYPE);
        a.loadThis(); a.push(1); a.newArray(Type.INT_TYPE); a.dup(); a.push(0); a.push(7);
        a.arrayStore(Type.INT_TYPE); a.putField(gpu,"memory",Type.getType(int[].class));
        a.returnValue(); a.endMethod();
    }
}
