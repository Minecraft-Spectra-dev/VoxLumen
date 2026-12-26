"""Verify a VoxLumen release jar without launching Fabric or touching a GPU."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZipFile

if __package__:
    from .artifact import check_identity
else:
    from artifact import check_identity

parser = argparse.ArgumentParser()
parser.add_argument("jar",type=Path)
parser.add_argument("--validator", default=shutil.which("spirv-val"))
parser.add_argument("--require-dlss",action="store_true")
args = parser.parse_args()
def require(test,message):
    if not test:
        raise ValueError(message)

with ZipFile(args.jar) as z, tempfile.TemporaryDirectory() as tmp:
    names = z.namelist()
    require(z.testzip() is None and len(names)==len(set(names)),"CRC failure or duplicate entry")
    require(all(n.startswith(("dev/voxlumen/","dev/","META-INF/","voxlumen/","assets/voxlumen/","assets/")) or n in
                ("fabric.mod.json","voxlumen.mixins.json") for n in names),"Extraneous package")
    require(not any(n.startswith(("com/mojang/","net/minecraft/","org/lwjgl/","META-INF/services/"))
                    or "/Mock" in n or "/TransformService" in n or "/Checks.class" in n for n in names),"Game or tests packaged")
    mod = json.loads(z.read("fabric.mod.json"))
    check_identity(args.jar.name, mod, "26.4")
    require(mod.get("authors")==["Spectra"],"Wrong mod author")
    print(f"Checked {mod['name']} {mod['version']} by {mod['authors'][0]}")
    require(mod.get("icon")=="assets/voxlumen/icon.png","Missing mod icon metadata")
    icon=z.read(mod["icon"])
    require(icon.startswith(bytes.fromhex("89504e470d0a1a0a0000000d49484452")) and
            icon[16:20]==icon[20:24] and int.from_bytes(icon[16:20],"big")>=64,"Invalid mod icon")
    print("Fabric icon",int.from_bytes(icon[16:20],"big"),"px, SHA-256",hashlib.sha256(icon).hexdigest())
    require(not any(n in names for n in ("dev/voxlumen/Hud.class","voxlumen/hud.comp","voxlumen/hud.spv")),"Legacy HUD included")
    require("dev/voxlumen/SettingsScreen.class" in names,"Missing settings screen")
    defaults = z.read("voxlumen/default.properties").decode().splitlines()
    require({"waveStrength=100","interactionStrength=100"} <= set(defaults),"Missing independent wave controls")
    keys = set()
    for language in ("zh_cn","en_us"):
        messages=json.loads(z.read(f"assets/voxlumen/lang/{language}.json"))
        require(not keys or keys == set(messages), "Different language keys")
        keys = set(messages)
        for page in ("quality","lighting","water","clouds","grading"):
            require(messages.get("voxlumen.page."+page),"Missing category "+page)
        for tone in ("aces","agx","reinhard","linear"):
            require(messages.get("voxlumen.toneMap."+tone) and messages.get("voxlumen.hint.toneMap."+tone),"Missing mapper "+tone)
        for line in defaults:
            key = line.partition("=")[0]
            if not line or line.startswith("#") or key in ("terrainMiB","dynamicQuads","reconstruction","toneMap"):
                continue
            require(messages.get("voxlumen."+key) and messages.get("voxlumen.hint."+key),"Missing setting "+key)
        require(all(f"voxlumen.mode.{m}" in messages for m in ("native","dlaa","quality","balanced","performance","ultra_performance")),"Missing modes")
    require(mod["environment"]=="client" and mod["depends"]["minecraft"]=="26.4.x","Wrong game target")
    cfg = json.loads(z.read(mod["mixins"][0]))
    for name in cfg["client"]:
        require(cfg["package"].replace(".","/")+"/"+name+".class" in names, "Missing mixin "+name)
    classes = [z.read(n) for n in names if n.endswith(".class")]
    require(all(c[:4]==bytes.fromhex("cafebabe") and int.from_bytes(c[6:8],"big")==69 for c in classes),"Class version")
    content = b"".join(classes)
    require(b"vkCmdBuildAccelerationStructuresKHR" in content and b"vkCmdDispatch" in content and
            b"vkCmdCopyBufferToImage" in content, "Missing RT path")
    for symbol in (b"vkCmdDraw",b"vkCreateGraphicsPipelines",b"vkQueueWaitIdle",b"vkDeviceWaitIdle"):
        require(symbol not in content,"Unexpected rendering or wait command "+repr(symbol))
    print(f"Checked {len(classes)} Java 25 classes / {len(cfg['client'])} client mixins")
    if args.require_dlss:
        require("voxlumen/win64/voxlumen_ngx.dll" in names,"Missing native DLSS bridge")
    if "voxlumen/win64/voxlumen_ngx.dll" in names:
        signed = z.read("voxlumen/win64/nvngx_dlss.dll")
        bridge = z.read("voxlumen/win64/voxlumen_ngx.dll")
        require(hashlib.sha256(signed).hexdigest()=="d00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e","DLSS release DLL")
        require(hashlib.sha256(bridge).hexdigest()==z.read("voxlumen/win64/bridge.sha256").decode().strip(),"NGX bridge")
        engine = "VoxLumen-" + mod["version"].removesuffix("-dev")
        require(engine.encode("ascii")+b"\0" in bridge, "NGX bridge version mismatch, rebuild native components")
        require("voxlumen/win64/NVIDIA-RTX-SDK-LICENSE.txt" in names,"NVIDIA notice")
        print("NVIDIA DLSS SDK runtime and JNI bridge hashes OK")
    shaders=("clouds","trace","local","resolve","upscale","sr_prepare","sr_finish",
             "wind","water_contact","water_step","water_normals","water_light","water_focus","water_volume")
    require({n for n in names if n.endswith(".spv")}=={f"voxlumen/{s}.spv" for s in shaders},"Unexpected shader manifest")
    for shader in shaders:
        raw = z.read(f"voxlumen/{shader}.spv")
        require(raw[:4]==bytes.fromhex("03022307") and len(raw)%4==0,"Invalid SPIR-V")
        if args.validator:
            path = Path(tmp)/(shader+".spv")
            path.write_bytes(raw)
            subprocess.run([args.validator,"--target-env","vulkan1.2",str(path)],check=True)
        print(shader,"bytes",len(raw),"spirv-val OK" if args.validator else "header only, spirv-val unavailable")
    print("SHA-256",hashlib.sha256(args.jar.read_bytes()).hexdigest())
