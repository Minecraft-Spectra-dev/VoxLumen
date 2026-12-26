package dev.voxlumen;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.vulkan.VK;

/** Only the two versioned files from this mod's release jar are extracted. No driver files are modified. */
final class Ngx {
    private Ngx() {}
    private static Path directory;
    private static final String RUNTIME="d00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e";
    private static String sha(Path file) throws IOException {
        try(var in=Files.newInputStream(file)) {
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            byte[] buf=new byte[65536];
            for (int n;(n=in.read(buf))!=-1;) digest.update(buf,0,n);
            return HexFormat.of().formatHex(digest.digest());
        } catch(NoSuchAlgorithmException ex) { throw new AssertionError(ex); }
    }
    private static Path extract(Path root,String name,String hash) throws IOException {
        Path file=root.resolve(name);
        if (Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) && sha(file).equals(hash)) return file;
        try (var stream=Ngx.class.getResourceAsStream("/voxlumen/win64/"+name)) {
            if(stream==null) throw new FileNotFoundException("Missing "+name+" in this build");
            Path temp=Files.createTempFile(root,"ngx-",".part");
            try {
                Files.copy(stream,temp,StandardCopyOption.REPLACE_EXISTING);
                if (!sha(temp).equals(hash)) throw new IOException("Binary checksum mismatch for "+name);
                Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temp); }
        }
        return file;
    }
    private static synchronized Path load(Gpu gpu) throws IOException {
        if(directory!=null) return directory;
        if(!System.getProperty("os.name").startsWith("Windows") ||
                !("amd64".equals(System.getProperty("os.arch")) || "x86_64".equals(System.getProperty("os.arch"))))
            throw new IOException("NGX bridge requires Windows x64");
        String bridgeHash;
        try (var in=Ngx.class.getResourceAsStream("/voxlumen/win64/bridge.sha256")) {
            if(in==null)throw new IOException("This build does not include the Windows NGX bridge");
            bridgeHash=new String(in.readAllBytes(),java.nio.charset.StandardCharsets.US_ASCII).trim();
        }
        if(!bridgeHash.matches("[0-9a-f]{64}"))throw new IOException("Invalid bridge hash");
        Path root=gpu.encoder==null ? Path.of("build/gpu-test/ngx") :
                FabricLoader.getInstance().getGameDir().resolve(".fabric/voxlumen/ngx");
        root=Files.createDirectories(root.toAbsolutePath().resolve(bridgeHash.substring(0,16)));
        extract(root,"nvngx_dlss.dll",RUNTIME);
        Path bridge=extract(root,"voxlumen_ngx.dll",bridgeHash);
        System.load(bridge.toString());
        return directory=root;
    }
    static long start(Gpu gpu,Reconstruction mode,int width,int height,int[] size) throws IOException {
        var d=gpu.d;
        var caps=d.getCapabilities();
        if(!caps.VK_NVX_binary_import || !caps.VK_NVX_image_view_handle ||
           !caps.VK_KHR_buffer_device_address || !caps.VK_KHR_push_descriptor)
            throw new IOException("Required NGX device extensions unavailable");
        var pd=d.getPhysicalDevice();
        var instance=pd.getInstance();
        var provider=VK.getFunctionProvider();
        var dir=load(gpu);
        return open(instance.address(),pd.address(),d.address(),provider.getFunctionAddress("vkGetInstanceProcAddr"),
            d.getCapabilities().vkGetDeviceProcAddr,dir.toString(),mode.ngx,width,height,size);
    }
    private static native long open(long instance,long physical,long device,long gipa,long gdpa,String path,
                                    int preset,int outWidth,int outHeight,int[] size);
    static native void evaluate(long session,long cmd,long[] images,float jx,float jy,boolean reset,float millis);
    static native void release(long session);
}
