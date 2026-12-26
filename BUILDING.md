# 构建 VoxLumen

使用 JDK 25。在项目根目录运行 `.\gradlew.bat build`，成品在 `build/libs/`。构建会编译着色器并执行离线检查，不会启动 Minecraft。

## Windows 版 DLSS 支持

需要 PowerShell 7、MSVC x64、Vulkan 头文件和 [NVIDIA DLSS SDK 310.9.16](https://github.com/NVIDIA/DLSS/tree/9981c6350dc58c0ce21f024fd65e31e851c31689)。构建脚本会自动查找项目内的 `.gradle/sdk/DLSS` 和 `.gradle/sdk/Vulkan-Headers-1.4.341/include`。这两个本地目录不提交到 Git。SDK 根目录应包含 `include`、`LICENSE.txt` 以及 Windows x64 的静态库和发布版 DLL。Vulkan 头文件目录应包含 `vulkan/vulkan.h`。

使用其他安装位置时可分别覆盖路径。将 `JAVA_HOME` 指向 JDK 25 后运行以下命令。

```powershell
$env:VOXLUMEN_DLSS_SDK = 'D:\SDK\DLSS'
$env:VOXLUMEN_VULKAN_INCLUDE = 'D:\SDK\Vulkan\Include'
.\gradlew.bat clean build
```

未配置环境变量且没有本地 DLSS SDK 时，干净构建会跳过 NVIDIA 原生组件。启用 SDK 后，缺少头文件、库文件或哈希不匹配会导致构建失败。用下列命令校验发布包，安装了 SPIRV-Tools 时也可加 `--validator <spirv-val 路径>` 验证全部着色器。

```powershell
python tools/verify_archive.py build/libs/voxlumen-fabric-mc26.4-0.0.2.jar --require-dlss
.\gradlew.bat gpuSmoke -PgpuCase=water
.\gradlew.bat gpuSmoke -PgpuCase=weather
.\gradlew.bat gpuSmoke -PgpuCase=atmosphere
.\gradlew.bat gpuSmoke -PgpuCase=dlss-atmosphere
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

GPU 用例需要支持光追的显卡，DLSS 用例需要兼容的 NVIDIA RTX 显卡。`lighting` 会比较粒子遮挡、三色混光、手部遮挡、玻璃、阴影宽度和水面倒影的实际像素。`weather` 比较水波、反射、云层噪声与风速，覆盖云下、云内和云上视角。它还会比较分批更新与整图重算的逐像素误差，并在风停后验证图像完全一致。`presets` 会逐档调用 NGX。进入世界后，在日志里搜索 `NGX evaluate OK` 可确认 DLSS 已运行。

`atmosphere` 检查灰阶、四种色调映射、曝光补偿、对比度、阴影与高光、白平衡、色相、饱和度、自然饱和度、RGB 通道独立性、晴空、落日余晖和星光遮挡，并将两组体积云与 192 步参考图对比。`dlss-atmosphere` 对 DLSS 质量模式重复调色检查。`lighting` 还会在半影宽度为零时逐步提高日月阴影平滑度，检查过滤强度。原生测试允许使用非 NVIDIA 独立显卡。

`native-quality` 和 `quality` 检查静止与平移时的闪烁、对比度和边缘位置。`denoise` 和 `dlss-denoise` 各渲染 376 帧，检查暗墙噪声、屏幕四边的闪烁、细线、亮点、带间接光的开关灯、动态遮挡和静止半影。原生分辨率下，直接光硬阴影测试要求遮挡物移开后的第一帧与第 24 帧逐像素相同。用七盏灯和额外一盏强度为零的灯分别触发逐像素与密集光源路径，比较同一场景的 RGB 误差。`lighting` 还会在双手靠墙时逐像素比对全屏与局部手部查询。

NVIDIA 组件适用 SDK 中的许可条款。打包时脚本会把相关许可文本写入 JAR。This software contains source code provided by NVIDIA Corporation.

## 水体检查

`water` 从 GPU 回读水面高度、速度、日照、焦散和体积散射，验证隔墙、不同高度的水面、窗口移动、定格、日夜切换和密集光源。可以加 `-Pvalidation=true` 启用已安装的 Vulkan 验证层。`weather` 还会检查三档水波细节、波长、强度以及关闭动态水波后的倒影。
