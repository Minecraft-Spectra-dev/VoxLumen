# VoxLumen

给 Minecraft Java 版 26.4.x 用的客户端光追模组。它用 Vulkan 路径追踪绘制世界，保留原版界面，支持 NVIDIA DLSS 和 DLAA。

## 怎么用

1. 使用 Java 25 和 Fabric Loader 0.20.1 或更新版本。显卡需要支持 Vulkan 硬件光追。
2. 把 VoxLumen 的 JAR 放进游戏实例的 `mods` 文件夹，旧版记得移走。服务器不用装。
3. 在游戏里选用 Vulkan 后端，重启游戏。打开 **选项 → 视频设置 → VoxLumen 光线追踪**。

默认使用 DLSS 质量档和强降噪。想看清远处的树叶，可以试试 DLAA。想提高帧率，可以切到平衡或性能档。暗处还有噪点时，把每像素采样从 1 调到 2。

目前主要在 Windows x64 和 RTX 显卡上开发。其他替换地形渲染的模组可能冲突。

[从源码构建](BUILDING.md)
