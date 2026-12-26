"""Build from an existing 26.4 Loom cache, with no network and no game or GPU startup."""
import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import sys
import zipfile
from tools.artifact import artifact_info

P = pathlib.Path
root = P(__file__).resolve().parent
os.chdir(root)
cache = P(os.environ.get("GRADLE_USER_HOME", P.home()/".gradle"))/"caches"
loom = cache/"fabric-loom"/"26.4"
modules = cache/"modules-2"/"files-2.1"
build = root/"build"/"offline"
build.mkdir(exist_ok=True, parents=True)
jdk = P(os.environ["JAVA_HOME"])/"bin" if os.environ.get("JAVA_HOME") else P(shutil.which("javac")).parent
client = loom/"minecraft-client.jar"
info = json.loads((loom/"mojang_minecraft_info.json").read_text("utf8"))
assert info["id"] == "26.4" and info["javaVersion"]["majorVersion"] == 25
if hashlib.sha1(client.read_bytes()).hexdigest() != info["downloads"]["client"]["sha1"]:
    raise RuntimeError("The cached minecraft-client.jar does not match the local 26.4 manifest")
if "--client" in sys.argv:
    client = P(sys.argv[sys.argv.index("--client")+1]).resolve(strict=True)
    with zipfile.ZipFile(client) as game:
        version = json.loads(game.read("version.json"))["id"]
    if version != "26.4" and not (version.startswith("26.4.") and version[5:].isdigit()):
        raise ValueError("Unsupported Minecraft client "+version)
    print("Checking local client "+version, flush=True)
cp = [str(client)]
def library(coord, required=True):
    group, artifact, version, *extra = coord.split(":")
    name = "-".join([artifact, version] + extra) + ".jar"
    files = list((modules/group/artifact/version).glob("*/"+name))
    if not files:
        if required: raise FileNotFoundError(name)
        return
    cp.append(str(files[0]))

for lib in info["libraries"]:
    name = lib["name"]
    if len(name.split(":")) == 3:
        library(name, False)
platform = {"win32":"windows", "linux":"linux", "darwin":"macos"}[sys.platform]
if os.environ.get("PROCESSOR_ARCHITECTURE","").upper() == "ARM64" or (hasattr(os, "uname") and os.uname().machine in ("arm64","aarch64")):
    platform += "-arm64"
for artifact in ("lwjgl", "lwjgl-shaderc", "lwjgl-jemalloc"):
    library(f"org.lwjgl:{artifact}:3.4.3-mojang:natives-{platform}")
library("net.fabricmc:fabric-loader:0.20.1")
library("net.fabricmc:sponge-mixin:0.17.5+mixin.0.8.7")
for artifact in ("asm", "asm-tree", "asm-util", "asm-commons", "asm-analysis"):
    library(f"org.ow2.asm:{artifact}:9.10.1")

def run(tool, args):
    file = build/(tool+".args")
    file.write_text("\n".join('"'+str(x).replace("\\","/")+'"' for x in args), "utf8")
    subprocess.run([str(jdk/tool), *(["-J-Xmx384m","-J-XX:ActiveProcessorCount=2"] if tool=="javac" else []), "@"+str(file)], check=True)

def compile_java(dest, paths):
    if dest.exists(): shutil.rmtree(dest)
    dest.mkdir()
    src = sorted(str(f) for p in paths for f in P(p).rglob("*.java"))
    run("javac", ["-proc:none","-encoding","UTF-8","--release","25","-d",dest,"-cp",os.pathsep.join(cp)] + src)
    cp.insert(0, str(dest))

def invoke(name, *args):
    resources = ["tests/resources"]
    if "--check-jar" not in sys.argv:
        resources += ["src/main/resources","build/generated/shaders","build/generated/ngx"]
    jvm = ["--enable-native-access=ALL-UNNAMED","-Xmx256m","-XX:ActiveProcessorCount=2"]
    if name=="Checks" and "--indigo-dir" in sys.argv:
        directory = P(sys.argv[sys.argv.index("--indigo-dir")+1]).resolve(strict=True)
        for pattern in ("fabric-renderer-indigo-*.jar","fabric-renderer-api-v1-*.jar","mixinextras-*.jar","fabric-api-base-*.jar"):
            matches=list(directory.glob(pattern))
            if len(matches)!=1:
                raise RuntimeError("Provide a directory with one matching module each: "+pattern)
            cp.append(str(matches[0]))
        library("com.mojang:jtracy:1.14.42:natives-"+platform,False)
        jvm.append("-Dvoxlumen.indigoTest=true")
    run("java", jvm+["-cp", os.pathsep.join(resources+cp), "dev.voxlumen."+name, *args])

if __name__ == "__main__":
    resources = P("src/main/resources")
    shaders = P("build/generated/shaders/voxlumen")
    if "--check-jar" in sys.argv:
        archive=P(sys.argv[sys.argv.index("--check-jar")+1]).resolve(strict=True)
        cp.insert(0,str(archive))
        compile_java(build/"checks",["tests"])
        invoke("Checks")
        print("Checked packaged classes and resources from",archive)
        sys.exit()
    if "--shaders" in sys.argv:
        compile_java(build/"tools", ["tools"])
        invoke("Spirv", resources/"voxlumen", shaders)
        sys.exit()
    snapshot = "--dev" in sys.argv
    metadata, jar_name = artifact_info(info["id"], dev=snapshot)
    compile_java(build/"classes", ["src/main/java"])
    compile_java(build/"checks", ["tools", "tests"])
    invoke("Spirv", resources/"voxlumen", shaders)
    invoke("Checks")
    path = build / jar_name
    path.parent.mkdir(exist_ok=True, parents=True)
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as z:
        z.writestr(zipfile.ZipInfo("META-INF/MANIFEST.MF", (2026,1,1,0,0,0)),
                   "Manifest-Version: 1.0\r\nFabric-Mapping-Namespace: official\r\n\r\n")
        for base in (resources, build/"classes", shaders.parent, P("build/generated/ngx")):
            for f in sorted(base.rglob("*")):
                if base == shaders.parent and (f.suffix != ".spv" or not (resources/f.relative_to(base).with_suffix(".comp")).is_file()):
                    continue
                if f.is_file():
                    entry = zipfile.ZipInfo(f.relative_to(base).as_posix(), (2026,1,1,0,0,0))
                    if snapshot and entry.filename == "fabric.mod.json":
                        data = json.dumps(metadata, ensure_ascii=False).encode("utf8")
                    else:
                        data = f.read_bytes()
                    z.writestr(entry, data, compress_type=zipfile.ZIP_DEFLATED)
    print(path, path.stat().st_size, hashlib.sha256(path.read_bytes()).hexdigest())
