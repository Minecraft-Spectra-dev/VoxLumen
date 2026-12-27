"""Fetch build-time headers, the static loader and the verified DLSS SR runtime into .gradle/sdk."""
import hashlib
import pathlib
import shutil
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[3] / ".gradle" / "sdk"

DLSS_REPO = "https://github.com/NVIDIA/DLSS.git"
DLSS_COMMIT = "9981c6350dc58c0ce21f024fd65e31e851c31689"
DLSS_DLL_SHA256 = "d00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e"
DLSS_LIB_SHA256 = "7b9a5239c1145af5f645ab472aa066f9ea79db36ac819562312aae69d65f3765"

FFX_REPO = "https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK.git"
FFX_TAG = "v2.4.0"

VK_REPO = "https://github.com/KhronosGroup/Vulkan-Headers.git"
VK_TAG = "v1.4.341"


def sparse_fetch(repo: str, ref: str, patterns: list[str], dest: pathlib.Path, sentinel: str) -> None:
    if (dest / sentinel).is_file():
        print(f"Already present: {dest.relative_to(ROOT)}", flush=True)
        return
    with tempfile.TemporaryDirectory(prefix="vl-sdk-") as tmp:
        work = pathlib.Path(tmp) / "repo"
        work.mkdir()
        subprocess.run(["git", "init", "-q"], cwd=work, check=True)
        subprocess.run(["git", "remote", "add", "origin", repo], cwd=work, check=True)
        subprocess.run(["git", "config", "core.sparseCheckout", "true"], cwd=work, check=True)
        (work / ".git" / "info" / "sparse-checkout").write_text("\n".join(patterns) + "\n", encoding="utf-8")
        subprocess.run(["git", "fetch", "--depth", "1", "--filter=blob:none", "origin", ref], cwd=work, check=True)
        subprocess.run(["git", "checkout", "-q", "FETCH_HEAD"], cwd=work, check=True)
        dest.mkdir(parents=True, exist_ok=False)
        for item in work.iterdir():
            if item.name == ".git":
                continue
            target = dest / item.name
            if item.is_dir():
                shutil.copytree(item, target)
            else:
                shutil.copy2(item, target)
    print(f"Fetched {dest.relative_to(ROOT)}", flush=True)


def main() -> int:
    ROOT.mkdir(parents=True, exist_ok=True)
    dlss = ROOT / "DLSS"
    sparse_fetch(
        DLSS_REPO,
        DLSS_COMMIT,
        ["/include/*", "/lib/Windows_x86_64/x64/nvsdk_ngx_s.lib", "/lib/Windows_x86_64/rel/nvngx_dlss.dll", "/LICENSE.txt"],
        dlss,
        "lib/Windows_x86_64/x64/nvsdk_ngx_s.lib",
    )
    dll_path = dlss / "lib/Windows_x86_64/rel/nvngx_dlss.dll"
    if hashlib.sha256(dll_path.read_bytes()).hexdigest() != DLSS_DLL_SHA256:
        raise RuntimeError("Unexpected nvngx_dlss.dll SHA-256. Check Git LFS.")
    lib_path = dlss / "lib/Windows_x86_64/x64/nvsdk_ngx_s.lib"
    actual = hashlib.sha256(lib_path.read_bytes()).hexdigest()
    if actual != DLSS_LIB_SHA256:
        raise RuntimeError(f"Unexpected nvsdk_ngx_s.lib SHA-256: {actual}")

    sparse_fetch(
        FFX_REPO,
        FFX_TAG,
        [
            "/Kits/FidelityFX/api/include/*",
            "/Kits/FidelityFX/upscalers/include/*",
            "/Kits/FidelityFX/framegeneration/include/*",
            "/LICENSE.txt",
        ],
        ROOT / "FidelityFX",
        "Kits/FidelityFX/api/include/ffx_api.h",
    )

    sparse_fetch(
        VK_REPO,
        VK_TAG,
        ["/include/vulkan/*", "/include/vk_video/*"],
        ROOT / "Vulkan-Headers-1.4.341",
        "include/vulkan/vulkan.h",
    )
    print("All build-time SDK headers are ready in", ROOT)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
