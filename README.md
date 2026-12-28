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

新配置使用原生分辨率、每像素 2 次采样和强降噪，默认关闭超分、插帧和 Reflex。光追范围跟随原版视频设置中的渲染距离，实际可见地形受服务器视距、区块加载和显存预算限制。帧率偏低时，可以将 **每像素采样** 调到 1、缩短原版渲染距离，或在硬件支持时启用超分辨率。

DLSS 超分辨率和 DLAA 需要 NVIDIA RTX 显卡。在 **超分与帧生成** 中选择 DLSS、AMD FSR 或帧生成后，如果缺少相应的运行库，可按游戏提示选择 **下载并应用** 或 **本地导入** 补齐运行库。

想定位帧率瓶颈，可以打开 **光追与性能 → 性能日志**，在游戏实例的 `logs/latest.log` 中查找 `GPU stages`，对比各渲染阶段的平均耗时。

### 画面设置

- **光追与性能** 的自适应采样默认开启。原生分辨率、强降噪且至少两次反弹时，静止区域轮流刷新，运动物体和水面优先更新。树叶相邻面剔除默认关闭，开启后会移除相邻树叶之间的完整面，树冠和阴影可能更通透。
- **持续累积渲染** 适合固定机位。每帧沿用当前分辨率，持续累积间接光样本。移动视角、切换世界或场景变化后重新累积。每个输入像素额外使用 16 字节显存，原生 4K 约为 127 MiB。动态物体、波浪和界面仍然实时更新。
- **光照与阴影** 可调阴影边缘、间接补光、夜间亮度、手持光照、第一人称玩家投影和物体发光。矿脉按贴图颜色识别，资源包会影响识别结果。
- **体积光** 控制空气散射、日月光束和局部光源。空气浓度还会影响天空和雾。
- **材质与特效** 集中管理 LabPBR、视差、染色玻璃、火焰和熔岩。**水面与水下** 可调波浪、交互波纹、焦散、色散和水下体积光强度。
- **天空与天气** 可调大气、日月倾角、雨雪、积水、末地星环和龙战时的主岛亮度。**体积云** 可分别调整低层云和高层云，云层分辨率可设为 50%～150%。
- **曝光与镜头** 可调色调映射、自动曝光、明暗层次、泛光和镜头炫光。**色彩调整** 可调白平衡、色相、饱和度和 RGB 通道增益。

### LabPBR 资源包

在 Minecraft 资源包菜单中启用 LabPBR 1.3 资源包。**材质与特效 → LabPBR 材质** 默认开启，也可以随时关闭。VoxLumen 按游戏的资源包优先级查找同名附图，例如 `stone_n.png` 和 `stone_s.png`。只提供其中一张也能生效，切换资源包后自动重载。

方块、物品图集和独立实体纹理支持法线、环境遮蔽、平滑度、反射率、金属和自发光。孔隙度影响雨天积水，次表面散射用裁切材质的背光近似。水波和程序化熔岩保留专用渲染。每张附图图集的额外显存预算为 256 MiB，超出时会降低附图分辨率。

树叶和草地等非金属表面保留群系着色。金属的日月高光随视角移动，倒影随粗糙度变化。使用至少两次反弹并启用降噪、光线重建或渐进渲染时，金属复用间接光采样生成模糊倒影。单次反弹或没有可用滤波时，以一条反射光线和环境光近似。

在**材质与特效**中，**视差模式**默认选用**锐利**，按高度图的像素边界呈现台阶和凹槽侧壁。**平滑**会在相邻像素间连续插值高度和法线。**视差高度**控制最大凹入深度，范围 0% 到 50%，默认 30%。设为 0% 可单独关闭视差，保留法线和反射。

近处实心方块使用 `_n.png` 的透明度通道计算高度和日月光遮挡。视差跨过方块边缘时沿同一张材质循环采样，8 到 16 格之间按距离淡出。铜格栅等裁切材质保留原始孔洞。

### 交换配置

在设置首页选择 **导入配置**，或把单个 `.properties` 文件拖到设置页。导入仅修改草稿，未指定的项目保留原值。选择 **应用并返回** 才写入游戏实例的 `config/voxlumen.properties`，取消会放弃改动。**导出配置** 保存当前草稿，不能覆盖正在使用的配置文件。

从本次更新起，导出文件使用 UTF-8 编码，首个配置项为 `voxlumen.presetVersion=1`。这是预设格式版本，独立于模组版本。设置按固定键名排序，菜单改名、换语言和调整分组都不影响导入。以后新增的选项如果在旧预设中缺失，会保留当前草稿值。已移除的选项会被忽略。遇到过新的格式版本、重复键或无效的已知选项，导入会停止，草稿保持不变。

维护预设兼容性时，新增选项沿用现有格式。修改已有键名、单位或取值含义时，先在 `PresetFormat.migrate` 中转换旧值，再校验并合并。保留 [第 1 版测试预设](src/test/resources/presets/voxlumen-v1.properties) 用于验证后续版本仍能读取。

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
