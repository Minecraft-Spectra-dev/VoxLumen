# ![VoxLumen — Minecraft 实时路径追踪](https://github.com/user-attachments/assets/12d3d7ed-fcec-4cdb-bd4e-c6756222fd55)

VoxLumen 是 Minecraft Java 版的 Fabric 客户端模组。它用 Vulkan 路径追踪渲染游戏世界，保留原版游戏内界面。支持 **NVIDIA DLSS**、**DLAA** 和 **AMD FSR**，也可在原生分辨率下单独开启帧生成。

[**下载最新版**](https://github.com/Minecraft-Spectra-dev/VoxLumen/releases/latest) · [反馈问题](https://github.com/Minecraft-Spectra-dev/VoxLumen/issues)

## 安装

需要 **Minecraft 26.4.x**、**Fabric Loader 0.20.1+**、**Java 25+** 和支持 Vulkan 硬件光追的显卡。只需在客户端安装，无需 Fabric API 或光影包。

开发版可搭配 Flashback、Distant Horizons 或 SeedGen Vulkanite（需 Sodium 和 Fabric API）。Sodium 仅支持 **0.9.4（MC 26.4）**，其他版本或同时安装 Iris 时会停用光追。使用正式版 0.0.4 时请移除 Sodium。

1. 从发布页的 **Assets** 下载 `.jar` 文件，放入游戏实例的 `mods/` 目录。升级时移除旧版。
2. 打开 **选项 → 视频设置**，确认渲染后端为 **Vulkan**。如果切换了后端，请重启游戏。
3. 在 **视频设置 → VoxLumen 光线追踪** 中调整画质，选择 **应用并返回** 保存。

启动时，如果游戏资源已加载完毕，着色器仍在编译，VoxLumen 会显示编译进度。命中缓存时保留游戏原有的加载画面。

已在 Windows x64 上使用 NVIDIA RTX 显卡测试。AMD 显卡尚未实测。

## 画质与性能

默认以原生分辨率渲染，使用强降噪。选择内置的 **低画质（FSR 性能）** 预设并应用后，VoxLumen 会以每像素 1 次采样渲染，使用 FSR 性能档重建到输出分辨率，保留强降噪并关闭帧生成。FSR 运行库不可用时会回退到原生分辨率。

DLSS 和 DLAA 需要 NVIDIA RTX 显卡。开发版的厂商运行库按需下载，也可在游戏内从本地导入。已有的运行库会继续使用。

DLSS 帧生成会自动开启 NVIDIA Reflex，可选「开启」或「增强」。FSR 帧生成期间 Reflex 不可用。关闭帧生成后恢复此前的 Reflex 设置。

开发版的原生菜单和 Hyperion 共用十二个分类。**光追与性能** 可分别调整间接光的光路深度和镜面反射次数。**曝光与镜头** 中可选「自然」色调映射，让亮部过渡更柔和并保留光源颜色。景深默认关闭。

在 **团雾与云海 → 雾效模式** 选择「团雾」或「云海」。雾底高度使用世界 Y 坐标，厚度决定雾顶范围。想看山峰穿出云海，可先将雾底设为 58、厚度设为 36，站到 Y=100 以上俯瞰。覆盖率控制空隙，浓度控制通透度，流速设为 0 可让雾静止。低云和高空云层分别在 **体积云** 和 **高层云** 中调整。

树叶和草木在逆光下会透光。可在 **材质与特效** 中调节次表面散射强度，带有 LabPBR 散射数据的材质会优先使用贴图。

开发版支持光追环境光遮蔽和 ReSTIR 光照重采样。Windows x64 可选 NRD 降噪，DLSS-RR 使用自己的降噪路径。

在 **光追与性能 → 渲染阶段调试** 开启分屏，可对照最终画面和各阶段的光照。分屏会根据当前场景显示体积光、云层、水面和水下散射等内容。焦散光图左侧为浅水，右侧为深水。

在 **光追与性能 → 离线渲染** 开启并应用。未对外开放的单人世界会像 `/tick freeze` 一样暂停，玩家仍可移动取景。多人和局域网只固定本地取景时的画面，服务器继续运行。

停稳后以原生分辨率重新采样，移动、转向或变焦会重新开始。默认 1024 轮，可调范围为 64 到 4096 轮。渲染完成后保留成片，左上角进度条自动淡出。随时按 F2 截图都不会拍到进度条。若想去掉手部，取景前先按 F1。关闭离线渲染后恢复实时画质、超分和帧生成设置，并保留原先的世界冻结状态。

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

体积云的视觉效果参考了 [Violet Shader](https://github.com/G2F1SH/Violet-Shader/tree/fa4b3cc8dda9320ec2729b241699a29c5d87a4d5)。云雾、水体和调色也参考了春 v2、Foxy 和 Vibroscat 的游戏画面。第三方组件及许可见 [NOTICE.txt](src/main/resources/voxlumen/NOTICE.txt)。

This software contains source code provided by NVIDIA Corporation.
