# ![VoxLumen — Minecraft 实时路径追踪](https://github.com/user-attachments/assets/12d3d7ed-fcec-4cdb-bd4e-c6756222fd55)

VoxLumen 是 Minecraft Java 版的 Fabric 客户端模组。它用 Vulkan 路径追踪渲染游戏世界，保留原版界面。支持 **NVIDIA DLSS**、**DLAA** 和 **AMD FSR**，也可在原生分辨率下单独开启帧生成。

[**下载最新版**](https://github.com/Minecraft-Spectra-dev/VoxLumen/releases/latest) · [反馈问题](https://github.com/Minecraft-Spectra-dev/VoxLumen/issues)

## 安装

需要 **Minecraft 26.4.x**、**Fabric Loader 0.20.1+**、**Java 25+** 和支持 Vulkan 硬件光追的显卡。只需在客户端安装，无需 Fabric API 或光影包。

开发版可搭配 Flashback、Distant Horizons 或 SeedGen Vulkanite（需 Sodium 和 Fabric API）。Sodium 仅支持 **0.9.4（MC 26.4）**，其他版本或同时安装 Iris 时会停用光追。使用正式版 0.0.4 时请移除 Sodium。

1. 从发布页的 **Assets** 下载 `.jar` 文件，放入游戏实例的 `mods/` 目录。升级时移除旧版。
2. 打开 **选项 → 视频设置**，确认渲染后端为 **Vulkan**。如果切换了后端，请重启游戏。
3. 在 **视频设置 → VoxLumen 光线追踪** 中调整画质，选择 **应用并返回** 保存。

已在 Windows x64 上使用 NVIDIA RTX 显卡测试。AMD 显卡尚未实测。

## 画质与性能

默认以原生分辨率渲染，使用强降噪。帧率偏低时，可以把 **每像素采样** 从 2 降到 1、缩短原版渲染距离，或开启超分辨率。

DLSS 和 DLAA 需要 NVIDIA RTX 显卡。开发版的厂商运行库按需下载，也可在游戏内从本地导入。已有的运行库会继续使用。

开发版的原生菜单和 Hyperion 共用十个分类。**光追与性能** 可分别调整间接光的光路深度和镜面反射次数。景深默认关闭，可在 **曝光与镜头** 中开启。

开发版支持光追环境光遮蔽、ReSTIR 光照重采样和渲染阶段分屏。Windows x64 可选 NRD 降噪，DLSS-RR 和离线累积使用各自的降噪路径。

## 从源码构建

使用 JDK 25，在仓库根目录运行 `.\gradlew.bat build -Pdev`（Linux 下用 `./gradlew build -Pdev`）。开发版 JAR 位于 `build/libs/`。

<details>
<summary>Windows x64 发布包（含 NGX、FSR 和 NRD 接口）</summary>

安装 Visual Studio 2022 的 MSVC x64 工具链、CMake、Python 3.9+、Git 和 Git LFS 后，在 PowerShell 中运行以下命令。

```powershell
python src/tools/python/fetch_sdks.py
.\gradlew.bat clean build -PrequireDlss=true
```

[fetch_sdks.py](src/tools/python/fetch_sdks.py) 将构建依赖下载到 `.gradle/sdk/`，并在 Windows 上编译 NRD 4.18.0。

</details>

---

体积云的视觉效果参考了 [Violet Shader](https://github.com/G2F1SH/Violet-Shader/tree/fa4b3cc8dda9320ec2729b241699a29c5d87a4d5)。第三方组件及许可见 [NOTICE.txt](src/main/resources/voxlumen/NOTICE.txt)。

This software contains source code provided by NVIDIA Corporation.
