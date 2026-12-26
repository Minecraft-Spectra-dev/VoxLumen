package dev.voxlumen;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.platform.container.*;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.*;
import org.spongepowered.asm.service.*;
import java.io.*;
import java.net.URL;
import java.util.*;

/** Minimal test-only class provider. Mixin reads bytecode, no Knot, game, device or window is started. */
public final class TransformService extends MixinServiceAbstract implements IClassProvider, IClassBytecodeProvider,
        ITransformerProvider, IClassTracker, IGlobalPropertyService {
    private static final Map<IPropertyKey,Object> values=new HashMap<>();
    private record Key(String name) implements IPropertyKey {}
    public String getName() { return "VoxLumenOffline"; }
    public boolean isValid() { return true; }
    public MixinEnvironment.Phase getInitialPhase() { return MixinEnvironment.Phase.DEFAULT; }
    public IClassProvider getClassProvider() { return this; }
    public IClassBytecodeProvider getBytecodeProvider() { return this; }
    public ITransformerProvider getTransformerProvider() { return this; }
    public IClassTracker getClassTracker() { return this; }
    public IMixinAuditTrail getAuditTrail() { return null; }
    public IFeatureValidator getFeatureValidator() { return (info,cls)->{ throw new AssertionError("Unexpected enum extension"); }; }
    public IAdviceProvider getAdviceProvider() { return (level,mixin)->"Unsupported test classfile"; }
    public Collection<String> getPlatformAgents() { return List.of(); }
    public IContainerHandle getPrimaryContainer() { return new ContainerHandleVirtual("VoxLumenOffline"); }
    public InputStream getResourceAsStream(String name) { return getClass().getClassLoader().getResourceAsStream(name); }
    public URL[] getClassPath() { return new URL[0]; }
    public Class<?> findClass(String name) throws ClassNotFoundException { return findClass(name,false); }
    public Class<?> findClass(String name,boolean init) throws ClassNotFoundException {
        if (init && (name.startsWith("net.minecraft.") || name.startsWith("com.mojang.")))
            throw new AssertionError("Runtime initialization prohibited in offline mixin checks");
        return Class.forName(name,init,getClass().getClassLoader());
    }
    public Class<?> findAgentClass(String name,boolean init) throws ClassNotFoundException { return findClass(name,init); }
    public ClassNode getClassNode(String name) throws ClassNotFoundException,IOException { return getClassNode(name,false,0); }
    public ClassNode getClassNode(String name,boolean transform) throws ClassNotFoundException,IOException {
        return getClassNode(name,transform,0);
    }
    public ClassNode getClassNode(String name,boolean transform,int flags) throws ClassNotFoundException,IOException {
        try (var in=getResourceAsStream(name.replace('.','/')+".class")) {
            if (in==null) throw new ClassNotFoundException(name);
            var node=new ClassNode();
            new ClassReader(in).accept(node,flags);
            return node;
        }
    }
    public Collection<ITransformer> getTransformers() { return List.of(); }
    public Collection<ITransformer> getDelegatedTransformers() { return List.of(); }
    public void addTransformerExclusion(String name) {}
    public void registerInvalidClass(String name) {}
    public boolean isClassLoaded(String name) { return false; }
    public String getClassRestrictions(String name) { return ""; }
    public IPropertyKey resolveKey(String name) { return new Key(name); }
    @SuppressWarnings("unchecked") public <T> T getProperty(IPropertyKey key) { return (T)values.get(key); }
    public void setProperty(IPropertyKey key,Object value) { values.put(key,value); }
    @SuppressWarnings("unchecked") public <T> T getProperty(IPropertyKey key,T def) { return (T)values.getOrDefault(key,def); }
    public String getPropertyString(IPropertyKey key,String def) { return Objects.toString(values.get(key),def); }
    IMixinTransformer transformer() { return getInternal(IMixinTransformerFactory.class).createTransformer(); }
}
