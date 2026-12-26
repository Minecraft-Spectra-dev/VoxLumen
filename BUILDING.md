# 构建 VoxLumen

使用 JDK 25。在项目根目录运行 `.\gradlew.bat build`，成品在 `build/libs/`。构建会编译着色器并执行离线检查，不会启动 Minecraft。

## Windows 版 DLSS 支持

需要 PowerShell 7、MSVC x64、Vulkan 头文件和 [NVIDIA DLSS SDK 310.9.16](https://github.com/NVIDIA/DLSS/tree/9981c6350dc58c0ce21f024fd65e31e851c31689)。先把下面两个环境变量改为本机路径。第二个目录下应有 `vulkan/vulkan.h`。

```powershell
$env:VOXLUMEN_DLSS_SDK = 'D:\SDK\DLSS'
$env:VOXLUMEN_VULKAN_INCLUDE = 'D:\SDK\Vulkan\Include'
.\gradlew.bat clean build
```

未设置这两个变量时，干净构建不包含 NVIDIA 原生组件。可用 `python tools/verify_archive.py <成品路径> --require-dlss` 检查打包内容。装有 SPIRV-Tools 时，加 `--validator <spirv-val 路径>` 验证 SPIR-V。

NVIDIA 组件适用 SDK 中的许可条款。打包时脚本会把相关许可文本写入 JAR。This software contains source code provided by NVIDIA Corporation.
