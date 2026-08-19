# WaveStudio 结构说明

本轮重构只移动职责和建立内部模块 seam，不改变音频算法、默认参数、UI 交互或文件格式。

## 核心协调层

- `AudioEngineViewModel.kt`：保留应用状态协调、采集/导入任务编排、录音会话协调和公开 UI 操作。
- `OscopeAppScreen.kt`：主页面状态收集与界面编排。
- `PortraitSettingsSection.kt`：设置页渲染。
- `PortraitSettingsContract.kt`：设置页输入状态与动作契约。

## 已提取模块

- `RealtimeFilterChain.kt`：无装箱实时滤波链、RC/反向 RC 系数和滤波状态。
- `OfflineFilterDesign.kt`：导入音频使用的离线 RC、双二阶及 EQ 运算。
- `WaveformSampling.kt`：峰值降采样和线性重采样。
- `AudioPlaybackController.kt`：Media3 播放生命周期与播放进度状态。
- `RecordingCatalogStorage.kt`：录音目录 JSON 持久化及文件清理。
- `SimpleTriggerEngine.kt`：Trigger、周期估计和显示对齐的深模块，外部接口保持不变。

## 运行链路

`AudioRecord / 导入音频 -> 实时或离线滤波 -> 波形与 Trigger -> WAV 或 AAC/M4A`

录音写入顺序、滤波顺序和 Trigger 的当前实际接入路径均不得因文件拆分而改变。

## 验证

结构调整后至少运行：

`JAVA_HOME='/Applications/Android Studio.app/Contents/jbr/Contents/Home' ./gradlew compileDebugKotlin testDebugUnitTest --rerun-tasks`

Gradle/JVM 测试只能证明源码、算法测试和构建链通过；真实麦克风、MediaCodec 和录音文件兼容性仍属于设备验证范围。
