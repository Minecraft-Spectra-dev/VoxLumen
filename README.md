# ![VoxLumen — Minecraft 实时路径追踪](https://github.com/user-attachments/assets/12d3d7ed-fcec-4cdb-bd4e-c6756222fd55)

VoxLumen 是 Minecraft Java 版的 Fabric 客户端模组。它用 Vulkan 路径追踪渲染游戏世界，保留原版界面。支持 **NVIDIA DLSS**、**DLAA** 和 **AMD FSR**，也可在原生分辨率下单独开启帧生成。

[**下载最新版**](https://github.com/Minecraft-Spectra-dev/VoxLumen/releases/latest) · [更新记录](CHANGELOG.md) · [反馈问题](https://github.com/Minecraft-Spectra-dev/VoxLumen/issues)

本文介绍 `main` 分支。下载发布版后，请以对应版本的发布说明为准。[未发布的改动](CHANGELOG.md#未发布)可能尚未包含在下载包中。

## 安装

需要 **Minecraft 26.4.x**、**Fabric Loader 0.20.1+**、**Java 25+** 和支持 Vulkan 硬件光追的显卡。无需 Fabric API 或光影包，服务端也无需安装。

1. 从发布页的 **Assets** 下载 `.jar` 文件，放入游戏实例的 `mods/` 目录。升级时移除旧版。
2. 打开 **选项 → 视频设置**，确认渲染后端为 **Vulkan**。如果切换了后端，请重启游戏。
3. 在 **视频设置 → VoxLumen 光线追踪** 中调整画质，选择 **应用并返回** 保存。

已在 Windows x64 上使用 NVIDIA RTX 显卡测试。AMD 显卡可尝试原生模式，尚未实测。

**VoxLumen 与钠（Sodium）不兼容。** 同时安装时，游戏主菜单会显示提示，地形由钠渲染，VoxLumen 光追停用。要启用光追，请移除钠并重启游戏。其他替换地形渲染的模组也可能与 VoxLumen 冲突。

## 画质与性能

新配置使用原生分辨率、每像素 2 次采样和强降噪，默认关闭超分、插帧和 Reflex。光追范围跟随原版视频设置中的渲染距离，实际可见地形受服务器视距、区块加载和显存预算限制。帧率偏低时，可以将 **每像素采样** 调到 1、缩短原版渲染距离，或在硬件支持时启用超分辨率。

DLSS 超分辨率和 DLAA 需要 NVIDIA RTX 显卡。在 **超分与帧生成** 中选择算法和档位后，可以查看预计渲染分辨率。FSR 帧生成固定为 2×。缺少运行库时，按提示选择 **下载并应用**，也可以从本地导入所需文件。

想定位帧率瓶颈，可以打开 **光追与性能 → 性能日志**，在游戏实例的 `logs/latest.log` 中查找 `GPU stages`，对比各渲染阶段的平均耗时。

## 设置速查

原生菜单有 10 个分类，共 96 项设置。在分类页按 Esc 或选择 **返回**，修改会留在草稿里。首页的 **恢复默认** 也只修改草稿。选择 **应用并返回** 保存所有分类的修改，或在首页按 Esc、选择 **取消** 放弃修改。

| 分类 | 常用设置 |
| --- | --- |
| 超分与帧生成 | DLSS、FSR、超分档位、帧生成、生成倍率和 Reflex |
| 光追与性能 | 每像素采样、光照降噪、光路深度、自适应采样、持续累积渲染、显存预算和性能日志 |
| 光照与阴影 | 阴影过渡宽度、日月阴影边缘平滑度、补光、手持光照、玩家投影和物体发光 |
| 体积光 | 空气浓度、日月光束、云隙光和局部光源散射 |
| 材质与特效 | [LabPBR 材质与视差](#labpbr-资源包)、染色玻璃原版纹理、火焰和熔岩 |
| 水面与水下 | 风浪、交互波纹、焦散、色散和水下体积光强度 |
| 天空与天气 | 大气、日月倾角、太阳光晕、雨雪、闪电、雨水坑和末地星环 |
| 体积云 | 卡通方块云、低层云、高层云、云影、云噪声密度和云层分辨率 |
| 曝光与镜头 | 色调映射、自动曝光、曝光补偿、明暗层次、泛光和镜头炫光 |
| 色彩调整 | 白平衡、色相偏移、饱和度、自然饱和度和 RGB 通道增益 |

- **卡通方块云** 默认关闭。打开体积云后可切换到单层柔边方块云。调高云噪声密度会缩小方块。关闭后恢复原有双层云设置。
- **自适应采样** 默认开启。原生分辨率、强降噪且光路深度至少为 2 时，静止区域轮流刷新，运动物体和水面优先更新。**树叶相邻面剔除** 默认关闭，开启后会移除相邻树叶之间的完整面，树冠和阴影可能更通透。
- **持续累积渲染** 适合固定机位。每帧沿用当前分辨率，持续累积间接光样本。移动视角、切换世界或场景变化后重新累积。每个输入像素额外使用 16 字节显存，原生 4K 约为 127 MiB。动态物体、波浪和界面仍然实时更新。
- **云噪声密度** 调整云团的纹理疏密，范围为 0%～100%。数值越高，云团越小、纹理越密。**云层分辨率** 调整渲染精度，范围为 50%～150%。

### 运行库与配置入口

VoxLumen 可以独立使用。安装支持新版工具栏的 [Hyperion](https://github.com/Minecraft-Spectra-dev/Hyperion) 后，侧栏由 Hyperion 绘制，运行库管理、预设校验和配置读写仍由 VoxLumen 处理。

| 操作 | VoxLumen 原生菜单 | 支持新版工具栏的 Hyperion |
| --- | --- | --- |
| 检查、下载或本地导入运行库 | 超分与帧生成 → 管理运行库，缺失时按钮显示所需数量 | 侧栏顶部 → 运行库 |
| [导入或导出配置](#交换配置) | 设置首页 → 导入配置 / 导出配置 | 侧栏顶部 → 导入配置 / 导出配置 |
| 保存草稿 | 应用并返回 | 应用 |

如果侧栏没有这三个入口，可从 Hyperion 标题栏打开原生设置。切换前请先应用或取消当前草稿。

### LabPBR 资源包

在 Minecraft 资源包菜单中启用 LabPBR 1.3 资源包。**材质与特效 → LabPBR 材质** 默认开启，也可以随时关闭。VoxLumen 按游戏的资源包优先级查找同名附图，例如 `stone_n.png` 和 `stone_s.png`。只提供其中一张也能生效，切换资源包后自动重载。

方块、物品图集和独立实体纹理支持法线、环境遮蔽、平滑度、反射率、金属和自发光。孔隙度影响雨天积水，次表面散射用裁切材质的背光近似。水波和程序化熔岩保留专用渲染。每张附图图集的额外显存预算为 256 MiB，超出时会降低附图分辨率。

树叶和草地等非金属表面保留群系着色。金属的日月高光随视角移动，倒影随粗糙度变化。使用至少两次反弹并启用降噪、光线重建或持续累积渲染时，金属复用间接光采样生成模糊倒影。单次反弹或没有可用滤波时，以一条反射光线和环境光近似。

在 **材质与特效** 中，**视差模式** 默认选用 **锐利**，按高度图的像素边界呈现台阶和凹槽侧壁。**平滑** 会在相邻像素间连续插值高度和法线。**视差高度** 控制最大凹入深度，范围 0% 到 50%，默认 30%。设为 0% 可单独关闭视差，保留法线和反射。

近处实心方块使用 `_n.png` 的透明度通道计算高度和日月光遮挡。视差跨过方块边缘时沿同一张材质循环采样，8 到 16 格之间按距离淡出。铜格栅等裁切材质保留原始孔洞。

### 交换配置

**内置预设** 随模组提供。原生设置首页可直接选择 **High**（每像素 2 次采样、云分辨率 150%）或 **Low**（每像素 1 次采样、云分辨率 90%）。在支持预设列表的 Hyperion 中，打开「导入配置」即可在列表顶部选择。载入只更新草稿，点击应用才会保存。两档均为只读，修改后可以另存为自定义预设。恢复默认仍使用原有的初始配置。

**导出配置** 会保存当前草稿，包括尚未应用的调整。覆盖同名自定义文件需要确认。导出时不能覆盖正在使用的 `config/voxlumen.properties`。预设目录中保留 `VoxLumen-preset-High`、`VoxLumen-preset-Low` 和原名 `VoxLumen-preset-Higt`，已有同名文件会保留在磁盘上。

**导入配置** 时选择一个 UTF-8 编码的 `.properties` 文件，也可以直接将文件拖到设置页。文件大小上限为 128 KiB。导入成功后先检查草稿，应用后才会写入当前配置。使用 Hyperion 新版工具栏时，本地预设列表读取游戏实例下的 `config/voxlumen/presets/`，也可选择其他位置的文件。

只想分享部分设置时，可以只保留格式版本和需要修改的键。例如，以下预设选择平滑视差，并将视差高度设为 25%。

```properties
voxlumen.presetVersion=1
parallaxMode=1
parallaxDepth=25
```

预设格式从第 1 版开始独立编号。菜单改名、切换语言或重新分组都不影响导入。新版读取旧预设时，缺少的选项沿用当前草稿值，已移除的选项会被忽略。超分算法和档位仍会联动。若文件中没有可识别的设置，或第 1 版预设含有重复键、无效值，导入会停止并保留原草稿。遇到更高的格式版本时，请先更新 VoxLumen。

维护预设兼容性时，新增选项沿用现有格式。修改已有键名、单位或取值含义时，先在 [PresetFormat.migrate](src/main/java/dev/voxlumen/PresetFormat.java) 中转换旧值，再校验并合并。保留 [第 1 版测试预设](src/test/resources/presets/voxlumen-v1.properties) 用于验证后续版本仍能读取。

## 从源码构建

使用 JDK 25，在仓库根目录构建开发快照。Windows PowerShell 运行 `.\gradlew.bat build -Pdev`，Linux 运行 `./gradlew build -Pdev`。构建会编译着色器、运行离线检查并校验 JAR。快照输出到 `build/libs/`，文件名形如 `voxlumen-fabric-mc26.4-0.0.4-dev.jar`。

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
