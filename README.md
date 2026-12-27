# VoxLumen
<img width="3840" height="1302" alt="voxlumen-06-Landscape" src="https://github.com/user-attachments/assets/12d3d7ed-fcec-4cdb-bd4e-c6756222fd55" />

# DLSS DLAA FSR
##给 Minecraft Java 版 26.4.x 用的客户端光追模组。它用 Vulkan 路径追踪绘制世界，保留原版界面，支持 NVIDIA DLSS、DLAA、光线重构（RR）、AMD FSR 和帧生成。
在 [GitHub Releases](https://github.com/Minecraft-Spectra-dev/VoxLumen/releases/latest) 的 **Assets** 中下载对应游戏版本的 JAR。当前构建使用 `voxlumen-fabric-mc26.4-0.0.3.jar` 这样的文件名。Windows x64 版已包含 DLSS 运行库和 JNI 桥接组件，无需单独安装 SDK。

## 怎么用

1. 使用 Java 25 和 Fabric Loader 0.20.1 或更新版本。显卡需要支持 Vulkan 硬件光追。
2. 把 VoxLumen 的 JAR 放进游戏实例的 `mods` 文件夹，旧版记得移走。服务器不用装。
3. 在游戏里选用 Vulkan 后端，重启游戏。打开 **选项 → 视频设置 → VoxLumen 光线追踪**。

默认使用 DLSS 质量档和强降噪。想看清远处的树叶，可以试试 DLAA。想提高帧率，可以切到平衡或性能档。暗处还有噪点时，把每像素采样从 1 调到 2。

### 画质与性能

在 **超分辨率与光线重构** 中选算法和画质档位。页面会显示预计的内部渲染分辨率和输出分辨率。想在原生分辨率下抗锯齿，DLSS 选 **DLAA**，FSR 选 **原生抗锯齿**。选择 **原生** 会关闭重建，仍可单独选择帧生成。

在 **帧生成与延迟** 中设置帧生成、倍率和 NVIDIA Reflex。DLSS 帧生成可在支持的显卡上选择 2×、3× 或 4×，FSR 帧生成支持 2×。倍数指每个真实帧加上插入帧的总数。插帧占用 GPU 时间，实际输出增幅还受显示刷新率、帧率上限和呈现方式影响。

### 运行库

DLSS 光线重构、DLSS 帧生成和 AMD FSR 需要额外的运行库。画质页右上方会显示缺少的项数。点这里可以提前补齐，返回时保留草稿。所需文件都齐全时，点 **管理运行库** 可以查看全部组件。启用兼容的 Hyperion 侧栏后，入口在 **超分与光线重构** 旁，安装窗口跟随侧栏主题。

如果在保存时仍有缺项，窗口会列出本次选择需要的运行库。可以分别下载，或一次补齐。

- **下载并应用** 会在所有文件就绪后保存设置。选择 **后台继续** 或按 Esc，下载仍会继续，稍后需要手动应用。
- **跳过并应用** 会保存设置。缺少运行库的功能会暂时关闭或回退，之后可以再安装。
- **本地导入** 可以选取可信的厂商 DLL，也可以将文件或文件夹直接拖入窗口，或按 Ctrl+V 粘贴路径。导入单个 DLL 时会在同一目录查找缺少的配套文件。点击 **打开目录** 可查看当前实例的 `.fabric/voxlumen/libs/`。

### 怎么判断插帧效果

在 **画质与性能** 打开 **性能日志**。进入世界、关闭菜单，等区块加载稳定，在游戏实例的 `logs/latest.log` 里搜索 `world FPS`。对比不同倍率时保持同一视角、输出分辨率和画质，记录垂直同步与帧率上限。切换配置后重新计时，通常约 5 秒输出一行。

| 日志字段 | 读数含义 |
| --- | --- |
| `world FPS` | 每秒实际渲染的世界帧数。估算插帧增幅时，先看开了插帧之后这个数还剩多少 |
| `presented FPS` | 同一时段内 Vulkan 成功接受的有效呈现次数，含生成帧。显示器能完整显示多少帧还取决于刷新率与呈现方式 |
| `P99` | 约 99% 的世界帧间隔不超过这个毫秒数。平均帧率相近时，数值越低通常越平稳 |

例如日志显示 `120 world FPS (240 presented FPS)`，说明开启 2× 后，每秒渲染约 120 个世界帧，加上生成帧共呈现约 240 次。若出现 `unavailable` 或 `Spatial fallback`，请先确认运行库和硬件支持。

## 设置

在 **选项 → 视频设置 → VoxLumen 光线追踪** 中选择分类。二级页只有开关、数值滑杆和多选项。选择 **返回** 或按 Esc 暂存当前页的更改，可以接着调整其他分类。在一级菜单选择 **应用并返回** 保存，选择 **取消** 或按 Esc 放弃全部修改。

| 一级菜单 | 二级设置 |
| --- | --- |
| 画质与性能 | 超分辨率与光线重构、画质档位、帧生成、生成倍率、NVIDIA Reflex、降噪、每像素采样、光路深度、光追距离、每帧构建区块段上限、性能日志 |
| 光照与材质 | 阴影过渡宽度、日月阴影边缘平滑度、日月倾角、手持光照、第一人称玩家实体、染色玻璃原版纹理、雨水坑及距离上限、体积光及各项散射参数、体积火焰、熔岩特效 |
| 水面波浪 | 动态水波、水波细节、风浪强度、交互强度、波长、波浪速度、水下焦散强度、水下色散强度、水下体积光强度 |
| 体积云 | 开关、质量、覆盖率、浓度、噪声密度、噪声层数、云底高度、厚度、风速、地面云影强度 |
| 调色 | 色调映射、自动曝光、曝光补偿、对比度、阴影亮度、高光亮度、色温、色调、色相偏移、饱和度、自然饱和度、红绿蓝通道增益 |

旧版的 `config/voxlumen.properties` 可以继续使用。缺少的选项采用默认值，第一次应用后写入文件。恢复默认值会保留手工指定的 `terrainMiB` 和 `dynamicQuads`。

## 天空与调色

晴天从深蓝天顶过渡到浅蓝地平线。日落时云层和水面会映出橙红余晖，入夜后逐渐出现星空。云层和雨天会遮挡星光。下界和末地沿用各自的背景。

调色在画面重建后生效，保留原版界面颜色。默认使用旧版 ACES 拟合曲线。AgX 的亮部过渡较柔和，Reinhard 降低高光反差，线性模式直接截断超出显示范围的亮部。对比度范围为 50% 到 150%，饱和度范围为 0% 到 200%，两者默认均为 100%。

在 **调色 → 自动曝光** 中点击按钮，循环切换下列选项。默认关闭，旧配置会沿用原来的亮度。启用后，进入洞穴时画面逐渐提亮，走回阳光下时更快压暗。自动调整限制在 −2.0 到 +2.5 EV，保留昼夜明暗差异。第一人称手部和界面不参与测光。

| 自动曝光 | 配置项 `autoExposure` | 如何选择 |
| --- | --- | --- |
| 关闭 | `OFF` | 固定曝光，适合在同一亮度下对比画面。 |
| 直方图 | `HISTOGRAM` | 降低天空和画面边缘的权重，去掉加权后最亮和最暗的各 5%。日常探索可以从这里开始。 |
| 对数平均 | `LOG_AVERAGE` | 全画面均匀采样，计算亮度的几何平均值。主体移到边缘时，测光结果变化较小。 |
| 中央重点 | `CENTER_WEIGHTED` | 越靠近画面中央，权重越高。适合观察逆光下的建筑或生物。 |
| 点测光 | `SPOT` | 只测量准星附近的小圆，半径为画面短边的 8%。适合从亮处看向暗洞。 |
| 高光优先 | `HIGHLIGHT_PRIORITY` | 按每个像素最亮的颜色通道测光，取第 96 到 99 百分位的亮部限制曝光，优先保留洞口、雪地和云层的细节。 |

**曝光补偿** 在所有模式下都生效，默认 0 EV，范围为 −4.0 到 +4.0 EV，每步 0.1 EV。设为 +1.0 EV 时，色调映射前的亮度翻倍，设为 −1.0 EV 时减半。开启自动曝光后，补偿叠加在测光结果上。手动编辑配置时，`exposureTenths=10` 对应 +1.0 EV。

| 颜色调整 | 范围与默认值 | 用法 |
| --- | --- | --- |
| 阴影亮度、高光亮度 | −100% 到 +100%，默认 0% | 分别控制暗部和亮部。逆光时可以提亮阴影、压低高光。 |
| 色温、色调 | −100 到 +100，默认 0 | 色温从冷蓝到暖黄，色调从绿色到洋红。 |
| 色相偏移 | −180° 到 +180°，默认 0° | 旋转色相，保持中性灰。 |
| 自然饱和度 | −100% 到 +100%，默认 0% | 优先调整较淡的颜色。普通饱和度设为 0% 时，画面始终为黑白。 |
| 红、绿、蓝通道增益 | 0% 到 200%，默认 100% | 单独调节进入色调映射之前的各通道亮度。 |

## 雨雪与雷暴

天气跟随原版世界和服务器。渲染器逐列读取游戏按群系、海拔和遮挡高度算出的雨雪范围。在雪线或群系交界处可以同时看见雨、雪和干燥地带。原版视频设置里的天气半径仍然有效。

雨丝会随风倾斜，仰视时缩短成雨滴。雪花会随风摆动并翻转，中景可以辨认六角轮廓，靠近后能看清冰晶上的侧枝和薄片。雨雪在画面重建后按输出分辨率绘制，墙壁和手部会挡住它们，透过玻璃还能看到窗外的雨雪。水下不绘制空中的雨雪。

雷暴会压暗云底、加重远景雨雾。露天的实心方块顶面淋雨后会变暗，部分位置可以看到倒影。雨点落地时会在原版碰撞位置溅起水花，数量受原版粒子设置影响。落在岩浆等高温表面时仍会冒烟。开启动态水波和风浪后，雨点会在水面激起小圈。波浪速度设为 0% 会一起定格这些波纹。

在 **光照与材质** 中可以关闭 **雨水坑**，地面的湿润和倒影会一起关闭，雨丝、落地水花和水面雨圈保持不变。**雨水坑距离上限** 可设为 1 到 32 个区块，默认 32。实际范围取该上限、光追距离和游戏视距中的最小值，靠近边界会渐隐。例如光追距离为 10 个区块且视距足够时，水坑最远可见约 160 格。空中的雨雪仍使用原版天气半径。

水坑按已加载区块的地表高度和当地降水类型判断。即使站在屋内或干燥群系，也能看见远处淋雨的路面。刚切换世界或提高距离时，渲染器会从近到远分帧补齐数据。

闪电沿原版落雷的位置生成。远处可以看到主干、被照亮的云层和水面的倒影，靠近后能看到逐渐变细的分枝与落点向上的电弧。连续回击会改变形状，地形会挡住电弧和照向方块的直射光。打开原版辅助功能里的隐藏闪电闪光选项后，只保留较暗的电弧，关闭云层、地面和雨雪的瞬时闪光。

渲染器最多同时绘制客户端收到的四道近处闪电。服务器没有发给客户端的落雷不会凭空出现。雷声、雷击伤害、起火以及避雷针等机制由原版控制。

## 熔岩与火焰

在 **光照与材质** 中可以分别开关 **体积火焰** 和 **熔岩特效**。两项默认开启，旧配置缺少对应字段时也会开启。选择 **应用并返回** 后生效，关闭特效仍保留光源。也可以在 `config/voxlumen.properties` 中将 `volumetricFire` 或 `enhancedLava` 设为 `false`，下次启动时使用原版火焰或熔岩动画。

熔岩表面会缓慢翻动，冷却的暗红色表层之间露出橙色亮缝，垂直熔岩流的纹理向下流动。远处的细纹逐渐淡出，大片熔岩的表面亮度单独控制。原版液面高度、方块边界和选框保持不变，附近方块仍会受到熔岩照明。

方块火、营火、火把、点燃的蜡烛和生物身上的火焰都有体积。绕到侧面或从上往下看，能看到火舌在不同深度交叠，木柴、墙体和生物会挡住后面的火焰。灵魂火保留蓝色，铜火把保留绿色。手持火把的火苗随物品倾斜，木柄不再整根发光。

渲染器只在视线穿过火焰时采样。每条视线最多混合前后两团火，远处和倒影降低采样次数。烟雾只混合最前面的一层，避免多团烟遮住视线。

## 体积光

在 **光照与材质 → 体积光** 打开总开关。默认开启，质量为中。站在背光处，侧看阳光穿过树叶或天窗，可以看到光束延伸到地面。染色玻璃会给穿过的光束着色。夜里，月光和附近的灯笼也能照亮空气。关闭总开关会同时关闭空气和水下光束，保留表面光照、水底焦散、体积云与雨雪雾。

| 设置 | 默认值与范围 | 调节效果 |
| --- | --- | --- |
| 体积光质量 | 中，低 / 中 / 高 | 提高空气采样密度和水下积分步数。灯光较多时可以先试低档。 |
| 空气体积光距离 | 64 格，8～192 格 | 上限为实际光追距离。室内可降低到 24～32 格，让采样集中在近处。 |
| 空气浓度 | 100%，0～300% | 增加空气中的散射与衰减。设为 0% 可单独关闭空气体积光。 |
| 空气前向散射 | 55%，0～90% | 越高越突出逆光。设为 0% 时各方向散射相同。 |
| 阳光光束强度、月光光束强度 | 各 100%，0～300% | 分别调节日夜的光束，同时影响空气和水下。 |
| 局部光源散射 | 100%，0～300% | 调节发光方块和手持光源的散射。手持物品还受 **手持光照** 控制。 |
| 闪电体积光强度 | 100%，0～300% | 调节空气中的闪光。原版的隐藏闪电闪光选项优先。 |
| 云隙光强度 | 100%，0～100% | 需要开启体积云。调节云层对空气光束的遮挡，独立于地面云影。 |
| 水下体积光强度 | 100%，0～300% | 位于 **水面波浪**。设为 0% 可单独关闭水下光束，水的吸收、反射和折射保持不变。 |

空气采用单次散射，沿视线分层采样光源可见度，再按实际命中距离合成。低、中、高三档分别使用 12、24、40 层。每条采样光路从附近光源中选取影响较大的 2 个（低）或 4 个（中、高）。水下光束沿首个可见水段计算，最长 24 格。透过玻璃时按穿过的介质分段合成，强折射下的空气光束使用原视线近似。镜面反射路径没有独立的体积光积分。

## 水面与云层

水波和体积云默认开启，质量均为中档。近处的波纹会互相叠加，也会被岸边挡住。船身和两支桨各自推水，转弯时尾迹会随航线弯曲。玩家和生物涉水、游泳，物品或箭落水时也会留下不同的波纹。水波只改变画面，原版水位、浮力和碰撞保持不变。

晴天从岸上往浅水里看，阳光经过波浪折射，会在水底和水下侧壁汇成移动的亮纹。亮纹两侧可以看到细微的暖色和冷色彩边。靠近浅色沙底最容易看清，深水和远处会逐渐淡化。潜入水下还能看到阳光穿过缝隙形成的光束。

在 **水面波浪** 里可以分别调节以下强度。

| 选项 | 范围与默认值 | 用法 |
| --- | --- | --- |
| 风浪强度 | 0% 到 200%，默认 100% | 调节海面涌浪和细波。设为 0% 可以单独看船尾波和落水圈。 |
| 交互强度 | 0% 到 300%，默认 100% | 调节涉水、划船和落水产生的波纹。设为 0% 关闭交互，保留风浪。 |
| 水下焦散强度 | 0% 到 100%，默认 85% | 调节水下亮纹的明暗对比。0% 关闭焦散和色散，保留水面波动和水下光束。 |
| 水下色散强度 | 0% 到 200%，默认 100% | 调节风浪形成的焦散彩边。0% 保留亮纹，去掉彩边。 |

波浪速度设为 0% 会定格水波，焦散仍跟随太阳和遮挡物的位置变化。关闭动态水波后水面平静，波浪产生的焦散也会消失。

结冰的水面保持静止，冰洞里的水仍会起波。隔着一层薄冰可以看清水底，穿过的冰层越厚，远处的轮廓越淡。透过水下玻璃看鱼，玻璃两侧的水都会影响颜色和清晰度。镜头进入水、冰或玻璃时，光线也会从相应的介质中出发。

体积云在有日月的维度生效。覆盖率控制天空中有云的面积，浓度控制透光程度，噪声密度控制云团大小。想要更细碎的云，可以先把噪声密度从 100% 调到 150%。云底默认在 Y=700，厚 440 格。风速设为 0% 可以停止移动，地面云影强度设为 0% 只关闭云影。云层与水面倒影共用同一份天空采样结果。

云层根据视线穿过的噪声范围调整采样间距，减少远处的水平条纹。云图按世界方向存储，缓慢漂移时每帧更新四分之一，完全静止后跳过重复计算。快速移动、改变高度、切换天气或修改云层设置时会重算整张云图。降低云层质量可以减少视线和遮光采样。

## 性能与降噪

标准和强降噪会根据相机移动、表面方向、深度变化和近期亮度波动调整历史权重。标准档使用 3×3 邻域，强档对漫反射表面使用 5×5 邻域。静止时，两档分别最多保留相当于 32 帧和 80 帧的历史权重。转动视角、开关灯或移动遮挡物时，渲染器会缩短或丢弃不可靠的历史。仅有直接光且使用硬阴影时跳过历史混合。第一人称手部和动态物体不复用静止地形的历史。方块纹理、直接发光和轮廓独立保留。

镜头静止时，冰层后方的间接光可以像漫反射表面一样累积。移动视角时会缩短这段历史，减少折射画面的拖影。积雪等明亮表面出现明显噪点时，渲染器会额外参考同一平面上的邻近像素，只平滑间接光。切换相机所在介质或大幅跳转游戏时间时会清空旧的光照历史。

开启降噪后，小型光源的软阴影分散到连续帧中采样。强降噪下，附近至少有 8 个光源且阴影过渡宽度足够时，紧邻的同一平面上最多 2×2 个像素共用一次局部光照计算。几何边缘、玻璃、金属和动态物体仍逐像素计算。标准降噪采用较小的过滤范围，关闭降噪会关闭历史累积。性能日志按实际世界渲染间隔计算帧率。

## 光照和玻璃

| 设置 | 默认值 | 效果 |
| --- | --- | --- |
| 染色玻璃原版纹理 | 关 | 关闭时保留 16 种染色玻璃及玻璃板的颜色、透射和反射。打开时使用当前资源包的纹理。 |
| 手持光照 | 开 | 主手和副手中的发光物品照亮周围。第一人称手和物品优先显示，透过玻璃仍能看见近处的墙。 |
| 第一人称玩家实体 | 开 | 第一人称下仍将玩家模型纳入光线追踪，可在金属、水面和玻璃中看到自身倒影，并参与阴影和间接光照计算，不遮挡第一人称视角。 |
| 阴影过渡宽度 | 67% | 从 0% 到 100% 连续调节日月及附近光源的半影宽度。宽度越大，过渡范围越宽，采样开销也会增加。 |
| 日月阴影边缘平滑度 | 100% | 从 0% 到 100% 控制 PCF 的过滤强度。仅平滑日月阴影边缘，保留方块纹理。关闭降噪、将宽度调到 0% 后仍可独立使用。 |
| 日月倾角 | 0° | 可调范围为 −80° 到 +80°。负值向北倾斜，正值向南倾斜。 |

两个滑块都设为 0% 可得到硬阴影。旧版阴影模糊的关、低、中、高分别映射到 0%、33%、67%、100%。PCF 关闭或旧版阴影模糊为关时，平滑度迁移为 0%，其余情况为 100%。

光源亮度读取方块当前的发光等级，红石灯等方块会随状态更新。完整方块按可见发光面采样，火把、灯笼和蜡烛等使用模型位置。火焰和烟雾粒子依然可见，二次光线和阴影光线会忽略粒子。局部直接光照合并视点 24 格内最近的 64 个光源，单个光源最多影响 15 格。

水面、玻璃和金属的倒影与直视场景使用同一条远景雾曲线。距离从视点一直累加到倒影中的物体。远景雾从有效光追距离的 78% 开始，在最远处与天空衔接。

已在 Windows x64 和 RTX 显卡上测试。支持 Vulkan 硬件光追查询的 AMD 显卡可尝试原生模式，尚未在 AMD 硬件上验证。DLSS 和 DLAA 需要兼容的 NVIDIA RTX 显卡，初始化失败时自动使用原生分辨率。其他替换地形渲染的模组可能冲突。

体积云的视觉参考为 [Violet Shader](https://github.com/G2F1SH/Violet-Shader/tree/fa4b3cc8dda9320ec2729b241699a29c5d87a4d5)。VoxLumen 使用独立的 Vulkan 实现，无需另装光影包。

## 从源码构建与验证

使用 **JDK 25**，所有构建、着色器编译、离线测试与归档校验均由 Gradle 驱动，产物输出至 `build/libs/`：

| 任务 | 命令 | 说明 |
| --- | --- | --- |
| 普通构建与完整校验 | `.\gradlew.bat build` | 编译着色器与 Java 25、打包 JAR，并自动运行 `offlineChecks`、`verifyArchive` 与 `checkJar`（已有缓存时可加 `--offline`） |
| 开发快照构建 | `.\gradlew.bat build -Pdev` | 不修改 `gradle.properties`，生成追加 `-dev` 的快照包（如 `voxlumen-fabric-mc26.4-0.0.3-dev.jar`） |
| 单独运行离线测试 | `.\gradlew.bat test` | 运行 Mixin 字节码转换、菜单模型、版本命名、CPU 模拟记录器与着色器断言 |
| 校验指定归档 | `.\gradlew.bat verifyArchive -PjarPath=<jar>` | 可附加 `-PrequireDlss=true` 强制核对 Windows DLSS 组件，或 `-PspirvVal=<路径>` 调用 `spirv-val` |

### Windows 版 DLSS 与 FSR 原生桥构建

构建含 Windows x64 DLSS 运行库与 JNI 桥的发布包需要 MSVC x64 工具链、Vulkan 头文件以及 [NVIDIA DLSS SDK 310.9.16](https://github.com/NVIDIA/DLSS/tree/9981c6350dc58c0ce21f024fd65e31e851c31689) 和 [AMD FidelityFX SDK v2.4.0](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK/tree/v2.4.0)。Gradle 会自动查找本地 `.gradle/sdk/DLSS`、`.gradle/sdk/FidelityFX` 与 `.gradle/sdk/Vulkan-Headers-1.4.341/include`（不提交到 Git），也可通过环境变量覆盖：

```powershell
$env:VOXLUMEN_DLSS_SDK = 'D:\SDK\DLSS'
$env:VOXLUMEN_FFX_SDK = 'D:\SDK\FidelityFX'
$env:VOXLUMEN_VULKAN_INCLUDE = 'D:\SDK\Vulkan\Include'
.\gradlew.bat clean build
.\gradlew.bat verifyArchive -PrequireDlss=true
```

可选的 `python src/tools/python/fetch_sdks.py` 使用 Git 和 Git LFS 准备 SDK，不参与编译。未配置环境变量且不存在相应本地 SDK 目录时，`compileNgx` 和 `compileFsr` 各自跳过；启用 SDK 后，缺失头文件、库文件或哈希不匹配将直接中止构建。变更 `gradle.properties` 中的版本后请执行 `clean build` 以同步重建原生桥。

### GPU 回归与实机检查

`volumetric` 系列用封闭顶棚、狭缝、染色玻璃和遮光墙对照检查散射强度、阴影、相机移动与水下光照。对照图保存在 `build/gpu-test/volumetric/`。

以下用例为按需执行的离屏 Vulkan 回归（不随 `build` 自动运行）。原生用例需要支持硬件光追的独立显卡。带 `dlss-`、`dlaa-`、`rr-` 或 `ultra-` 前缀的用例以及 `presets` 和 `quality` 需要兼容的 NVIDIA RTX 显卡。可加 `-Pvalidation=true` 启用本机 Vulkan 验证层。`storm` 和 `lightning` 系列会把对照图写入 `build/gpu-test/storm/`。`caustics` 和 `dlss-caustics` 会把同一浅水池开启焦散、关闭色散和关闭焦散的对照图写入 `build/gpu-test/caustics/`。

```powershell
.\gradlew.bat gpuSmoke -PgpuCase=dlss-rr
.\gradlew.bat gpuSmoke -PgpuCase=fsr
.\gradlew.bat gpuSmoke -PgpuCase=dlss-fg
.\gradlew.bat gpuSmoke -PgpuCase=dlss-mfg3
.\gradlew.bat gpuSmoke -PgpuCase=dlss-mfg
.\gradlew.bat gpuSmoke -PgpuCase=fsr-fg
.\gradlew.bat gpuSmoke -PgpuCase=native-dlss-fg
.\gradlew.bat gpuSmoke -PgpuCase=native-fsr-fg
.\gradlew.bat gpuSmoke -PgpuCase=fg-bench
.\gradlew.bat gpuSmoke -PgpuCase=water
.\gradlew.bat gpuSmoke -PgpuCase=heat
.\gradlew.bat gpuSmoke -PgpuCase=dlss-heat
.\gradlew.bat gpuSmoke -PgpuCase=rr-heat
.\gradlew.bat gpuSmoke -PgpuCase=fsr-heat
.\gradlew.bat gpuSmoke -PgpuCase=caustics
.\gradlew.bat gpuSmoke -PgpuCase=dlss-caustics
.\gradlew.bat gpuSmoke -PgpuCase=volumetric
.\gradlew.bat gpuSmoke -PgpuCase=dlss-volumetric
.\gradlew.bat gpuSmoke -PgpuCase=dlaa-volumetric
.\gradlew.bat gpuSmoke -PgpuCase=ultra-volumetric
.\gradlew.bat gpuSmoke -PgpuCase=fsr-volumetric
.\gradlew.bat gpuSmoke -PgpuCase=weather
.\gradlew.bat gpuSmoke -PgpuCase=storm
.\gradlew.bat gpuSmoke -PgpuCase=dlss-storm
.\gradlew.bat gpuSmoke -PgpuCase=ultra-storm
.\gradlew.bat gpuSmoke -PgpuCase=rr-storm
.\gradlew.bat gpuSmoke -PgpuCase=rr-ultra-storm
.\gradlew.bat gpuSmoke -PgpuCase=fsr-storm
.\gradlew.bat gpuSmoke -PgpuCase=lightning
.\gradlew.bat gpuSmoke -PgpuCase=dlss-lightning
.\gradlew.bat gpuSmoke -PgpuCase=ultra-lightning
.\gradlew.bat gpuSmoke -PgpuCase=rr-lightning
.\gradlew.bat gpuSmoke -PgpuCase=fsr-lightning
.\gradlew.bat gpuSmoke -PgpuCase=ice
.\gradlew.bat gpuSmoke -PgpuCase=dlss-ice
.\gradlew.bat gpuSmoke -PgpuCase=atmosphere
.\gradlew.bat gpuSmoke -PgpuCase=dlss-atmosphere
.\gradlew.bat gpuSmoke -PgpuCase=exposure
.\gradlew.bat gpuSmoke -PgpuCase=dlss-exposure
.\gradlew.bat gpuSmoke -PgpuCase=dlaa-exposure
.\gradlew.bat gpuSmoke -PgpuCase=rr-exposure
.\gradlew.bat gpuSmoke -PgpuCase=fsr-exposure
.\gradlew.bat gpuSmoke -PgpuCase=lighting
.\gradlew.bat gpuSmoke -PgpuCase=lamp
.\gradlew.bat gpuSmoke -PgpuCase=grass
.\gradlew.bat gpuSmoke -PgpuCase=presets
.\gradlew.bat gpuSmoke -PgpuCase=native-quality
.\gradlew.bat gpuSmoke -PgpuCase=quality
.\gradlew.bat gpuSmoke -PgpuCase=ultra-quality
.\gradlew.bat gpuSmoke -PgpuCase=denoise
.\gradlew.bat gpuSmoke -PgpuCase=dlss-denoise
.\gradlew.bat runClient
```

`heat`、`dlss-heat`、`rr-heat` 和 `fsr-heat` 会把熔岩湖、火焰与烟雾的对照图写入 `build/gpu-test/heat/`。

离屏测试默认从 `build/gpu-test/libs/` 查找额外运行库，可用 `-PlibDir=<目录>` 指定已有文件。帧生成用例会在单队列下逐张检查移动物体。支持异步计算时，还会回读模拟交换链的最后一批图像，核对直接写入与暂存复制两条路径的位移、次序、颜色和上下方向。`fg-bench` 以 4K 输出比较 RR 性能档 1× 至 4×、DLSS 性能档、FSR 性能档关／开插帧和原生模式。每组预热 24 帧，测量 144 个真实帧。模拟交换链的回调间隔无法反映显示器实际刷新率。进入世界后，在日志中搜索 `NGX evaluate OK` 可确认 DLSS 已运行。

NVIDIA 组件适用 SDK 中的许可条款，打包时 Gradle 会将相关许可文本写入 JAR。This software contains source code provided by NVIDIA Corporation.
