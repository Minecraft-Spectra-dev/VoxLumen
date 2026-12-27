# ![VoxLumen — Minecraft 实时路径追踪](https://github.com/user-attachments/assets/12d3d7ed-fcec-4cdb-bd4e-c6756222fd55)

VoxLumen 是 Minecraft Java 版的 Fabric 客户端模组。它用 Vulkan 路径追踪渲染游戏世界，保留原版界面。支持 **NVIDIA DLSS**、**DLAA** 和 **AMD FSR**，也可在原生分辨率下单独开启帧生成。

[**下载最新版**](https://github.com/Minecraft-Spectra-dev/VoxLumen/releases/latest) · [反馈问题](https://github.com/Minecraft-Spectra-dev/VoxLumen/issues)

## 安装

需要 **Minecraft 26.4.x**、**Fabric Loader 0.20.1+**、**Java 25+** 和支持 Vulkan 硬件光追的显卡。无需 Fabric API 或光影包，服务端也无需安装。

1. 从发布页的 **Assets** 下载 `.jar` 文件，放入游戏实例的 `mods/` 目录。升级时移除旧版。
2. 打开 **选项 → 视频设置**，确认渲染后端为 **Vulkan**。如果切换了后端，请重启游戏。
3. 在 **视频设置 → VoxLumen 光线追踪** 中调整画质，选择 **应用并返回** 保存。

已在 Windows x64 上使用 NVIDIA RTX 显卡测试。AMD 显卡可尝试原生模式，尚未实测。

**VoxLumen 与钠（Sodium）不兼容。** 同时安装时，游戏主菜单会显示提示，地形由钠渲染，VoxLumen 光追停用。要启用光追，请移除钠并重启游戏。其他替换地形渲染的模组也可能与 VoxLumen 冲突。

## 画质与性能

新配置使用原生分辨率、每像素 2 次采样和强降噪，默认关闭超分、插帧和 Reflex。升级时保留已保存的选择。帧率偏低时，可以将 **每像素采样** 调到 1、缩短光追距离，或在硬件支持时启用超分辨率。

DLSS 超分辨率和 DLAA 需要 NVIDIA RTX 显卡。选择 DLSS、AMD FSR 或帧生成后，如果缺少相应的运行库，可按游戏提示选择 **下载并应用** 或 **本地导入** 补齐运行库。

想定位帧率瓶颈，可以打开 **画质与性能 → 性能日志**，在游戏实例的 `logs/latest.log` 中查找 `GPU stages`，对比各渲染阶段的平均耗时。

### 画面设置

- **画质与性能** 的自适应采样默认开启。原生分辨率、强降噪且至少两次反弹时，静止区域轮流刷新，运动物体和水面优先更新。树叶相邻面剔除默认关闭，开启后会移除相邻树叶之间的完整面，树冠和阴影可能更通透。
- **持续累积渲染** 适合固定机位。每帧沿用当前分辨率，持续累积间接光样本。移动视角、切换世界或场景变化后重新累积。每个输入像素额外使用 16 字节显存，原生 4K 约为 127 MiB。动态物体、波浪和界面仍然实时更新。
- **光照与材质** 可调间接补光、夜间亮度、彩色玻璃透光染色、矿脉和粒子发光、传送门发光及龙战时的主岛亮度。矿脉按贴图颜色识别，资源包会影响识别结果。空气浓度同时影响天空、雾和体积光。
- **天空与体积云** 可调大气散射、远景雾、太阳光晕、双层云和末地星环。云层分辨率可以独立调到 50%～150%。**调色** 页可分别调节镜头炫光和泛光。

### 交换配置

在设置首页选择 **导入配置**，或把单个 `.properties` 文件拖到设置页。导入仅修改草稿，未指定的项目保留原值。选择 **应用并返回** 才写入游戏实例的 `config/voxlumen.properties`，取消会放弃改动。**导出配置** 保存当前草稿，不能覆盖正在使用的配置文件。

## 从源码构建

使用 JDK 25，在仓库根目录运行 `.\gradlew.bat build`（Linux 下用 `./gradlew build`）。加上 `-Pdev` 可生成开发快照。JAR 输出到 `build/libs/`。

<details>
<summary>Windows x64 发布包（含 DLSS 和 FSR 原生组件）</summary>

安装 MSVC x64 工具链、Python 3.9+、Git 和 Git LFS 后，在 PowerShell 中运行以下命令。

```powershell
python src/tools/python/fetch_sdks.py
.\gradlew.bat clean build -PrequireDlss=true
```

[fetch_sdks.py](src/tools/python/fetch_sdks.py) 会将 NVIDIA DLSS SDK、AMD FidelityFX SDK 和 Vulkan 头文件下载到 `.gradle/sdk/`。如果本地已有这些文件，可分别设置 `VOXLUMEN_DLSS_SDK`、`VOXLUMEN_FFX_SDK` 和 `VOXLUMEN_VULKAN_INCLUDE`，跳过第一条命令。

</details>

---

体积云的视觉效果参考了 [Violet Shader](https://github.com/G2F1SH/Violet-Shader/tree/fa4b3cc8dda9320ec2729b241699a29c5d87a4d5)。第三方组件及许可见 [NOTICE.txt](src/main/resources/voxlumen/NOTICE.txt)。

This software contains source code provided by NVIDIA Corporation.
