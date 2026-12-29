"""Fetch build-time headers, licenses and the static NGX loader. Build static NRD on Windows."""
import hashlib
import os
import pathlib
import shutil
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[3] / ".gradle" / "sdk"

DLSS_REPO = "https://github.com/NVIDIA/DLSS.git"
DLSS_COMMIT = "9981c6350dc58c0ce21f024fd65e31e851c31689"
DLSS_LIB_SHA256 = "7b9a5239c1145af5f645ab472aa066f9ea79db36ac819562312aae69d65f3765"

FFX_REPO = "https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK.git"
FFX_TAG = "v2.4.0"

VK_REPO = "https://github.com/KhronosGroup/Vulkan-Headers.git"
VK_TAG = "v1.4.341"

NRD_REPO = "https://github.com/NVIDIA-RTX/NRD.git"
NRD_COMMIT = "8f12a22fc90e6a3c7f5da4c9c3103633c842963a"  # v4.18.0


def build_nrd() -> None:
    sdk = ROOT / "NRD"
    build = ROOT / "nrd-vs"
    if not sdk.exists():
        subprocess.run(["git", "clone", "--depth", "1", "--branch", "v4.18.0", NRD_REPO, str(sdk)], check=True)
    rev = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=sdk, text=True).strip()
    if rev != NRD_COMMIT:
        raise RuntimeError(f"Unexpected NRD checkout {rev} at {sdk}")
    # NRD 4.18.0 tracks README.md with CRLF despite an eol=lf attribute.
    # Check its actual Git blob, since a clean checkout may report it modified.
    subprocess.run(["git", "diff", "--exit-code", "HEAD", "--", ".", ":(exclude)README.md"], cwd=sdk, check=True)
    readme = subprocess.check_output(["git", "hash-object", "--no-filters", "README.md"], cwd=sdk)
    if readme != subprocess.check_output(["git", "rev-parse", "HEAD:README.md"], cwd=sdk):
        raise RuntimeError(f"Modified NRD readme at {sdk}")
    # SPIR-V only, compiled into the /MT bridge. No NRI, vendor driver API or
    # VK_KHR_compute_shader_derivatives dependency on the player's machine.
    subprocess.run([
        "cmake", "-S", str(sdk), "-B", str(build), "-G", "Visual Studio 17 2022", "-A", "x64",
        "-DNRD_STATIC_LIBRARY=ON", "-DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded",
        "-DNRD_EMBEDS_DXBC_SHADERS=OFF", "-DNRD_EMBEDS_DXIL_SHADERS=OFF",
        "-DNRD_SUPPORTS_QUAD_INTRINSICS=OFF", "-DNRD_SUPPORTS_HISTORY_CONFIDENCE=OFF",
        "-DNRD_SUPPORTS_DISOCCLUSION_THRESHOLD_MIX=OFF", "-DNRD_SUPPORTS_CHECKERBOARD=OFF",
        "-DNRD_NORMAL_ENCODING=2", "-DNRD_ROUGHNESS_ENCODING=1"
    ], check=True)
    subprocess.run(["cmake", "--build", str(build), "--config", "Release", "--target", "NRD"], check=True)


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
        ["/include/*", "/lib/Windows_x86_64/x64/nvsdk_ngx_s.lib", "/LICENSE.txt"],
        dlss,
        "lib/Windows_x86_64/x64/nvsdk_ngx_s.lib",
    )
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
    if os.name == "nt":
        build_nrd()
    print("Build-time SDKs are ready in", ROOT)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
