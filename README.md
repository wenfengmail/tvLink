# tvLink

基于 Kotlin、Compose 的手机与电视协作工程，目标是在手机独立显示环境中运行应用，将画面和媒体声音传输至电视，并通过手机触摸板控制。

当前为 WIP：持续视频卡顿仍在排查，性能验收尚未通过，完整 V9 界面尚未实现。编译和单元测试通过不代表独立显示、音频、输入或电视实际呈现验收通过。

当前开发快照新增应用目录可见性与启动资格分离、正常第三方 GPU 采集接入，以及仅限自有测试源的声音停播租约、异常恢复和续期状态检查。本地四模块 1195 项单测及手机端 Debug 构建已通过，原 1162 项测试保留。最新自有源续期修复尚未完成真机复测；红果等第三方的手机停声、两轮原生 1080p60 性能验收均未通过。自有源停声实验默认关闭，不以整机静音代替目标应用独占。私有现场证据、设备参数、协调文件、签名密钥和本机专用脚本不随此快照公开。

## 应用与安装

| 模块 | 包名 | 用途 |
| --- | --- | --- |
| phone | `dev.tvlink.phone` | 手机端 |
| tv-receiver | `dev.tvlink.receiver` | 电视接收端 |
| test-source | `dev.tvlink.testsource` | 独立诊断测试源 |

Android 最低版本为 26。接收端需兼容 AVC 解码及网络连接；目前 Debug 原生诊断库构建 ARM64 和 ARMv7 两种 ABI。兼容性须在具体设备上验证。

下载对应 APK 后，通过系统安装界面主动安装。手机端需正常运行 Shizuku，并由用户主动授予 shell 用户服务权限；授权不代表独立显示、采集、输入、音频和息屏能力均可用。首次连接新设备仍需主动安全授权，后续可连接已信任设备。

Debug APK 使用调试签名，仅用于开发验证。CI 在临时 runner 上生成调试密钥，不使用或上传本地密钥。不同构建的签名可能不同，无法覆盖已有不同证书的安装；需使用匹配原证书的构建更新，保留已有数据。

## 构建

使用 JDK 17、Android SDK 36、Build Tools 35.0.0、NDK 27.3.13750724、CMake 3.22.1；Gradle Wrapper 固定为 8.11.1。配置 `ANDROID_HOME` 指向已安装 SDK。

```bash
sdkmanager 'platforms;android-36' 'build-tools;35.0.0' 'ndk;27.3.13750724' 'cmake;3.22.1'
bash scripts/ci-build.sh
```

也可仅编译 APK：

```bash
./gradlew :phone:assembleDebug :tv-receiver:assembleDebug :test-source:assembleDebug
```

APK 位于各模块 `build/outputs/apk/debug/`。Debug JNI 从项目 C 源码编译，Release 不包含 TCP 诊断库。

## 自动构建状态

包含此工作流的分支每次 push，以及 pull request 和手动触发，均执行四模块单测和三个 Debug APK 构建。成功运行后，可在 Actions 对应运行的 Artifacts 下载三个 APK；测试报告单独保存。流水线失败不会自动发布应用。

当前源码和工作流位于 `feature/tvlink-mvp`，未合并 `main`。查看源码时请选择此分支；仅含初始化 README 的 `main` 尚无构建工作流。构建结果以 Actions 对应提交的实际运行状态为准，不能用本地构建结果代替云端结果。

历史门禁测试使用公开合成回执和真实 SHA-256 校验，正式诊断入口保留原固定摘要与拒绝条件。四模块单测和三个 Debug APK 已在不含私有现场报告的干净源码目录中独立验证；私有现场报告不公开。

## 支持边界

正式媒体链路由手机和电视建立，电脑仅用于开发安装和调试，不作为媒体中转。受 DRM、FLAG_SECURE 或系统捕获限制保护的内容不支持；不通过 Root、刷机、解锁或绕过限制实现捕获。独立显示与声音捕获受系统和应用兼容性影响，失败须以实际结果为准。
