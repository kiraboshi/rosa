# 构建安卓版 Rosa 智能体

[English](README.md) · **中文** · [使用 Rosa](../README_zh.md)

默认构建的应用名称为 **Rosa 智能体**，可与上游 MobiInfer 并存。Kotlin 命名空间和基础应用 ID 仍为 `com.mobiinfer.demo`，安装时使用的应用 ID 为 `com.mobiinfer.demo.fork`。该版本不使用上游自动更新服务。

## 构建 CPU 调试版

此构建适用于 ARM64 安卓设备，最低 API 级别为 24，不包含 Hexagon 加速和图像生成。可运行的模型取决于设备内存和可用存储空间。

在 Linux 环境中准备 Git、Python 3、JDK 21、Android SDK 和平台工具。将 `ANDROID_HOME` 指向 SDK 目录，确保可以运行 `sdkmanager` 和 `adb`，不要设置 `HEXAGON_SDK_ROOT`。

```sh
sdkmanager "platforms;android-36.1" "build-tools;36.0.0" "ndk;27.0.12077973" "cmake;4.1.2"
git clone https://github.com/kiraboshi/rosa.git
cd rosa/Android-App/MobiInfer-Android
./gradlew -PenableVulkan=false -PnativeBuildJobs=3 :app:assembleDebug
```

连接手机，开启 USB 调试并授权电脑，在同一目录执行安装命令。

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

打开 **Rosa 智能体**，在**模型管理**中下载并加载对话模型，或配置在线模型。打开**智能体**开关，输入 `/tools` 查看可用工具。

## 其他构建方式

- 仅修改 Kotlin 或资源时，可以[复用对应版本的原生库](README.md#reuse-native-libraries-for-kotlin-or-resource-changes)。上游 APK 是构建输入，最终安装的是本仓库生成的 APK。
- 如需 Hexagon 加速和图像生成，请按[完整构建步骤](README.md#build-with-hexagon-and-image-generation)配置高通 SDK 并初始化子模块。
- 在 `Android-App/MobiInfer-Android` 中执行 `./gradlew :app:testDebugUnitTest` 运行 JVM 单元测试，并沿用构建时的 Gradle 参数。悬浮球、权限对话框和折叠屏布局需要在安卓设备上验证。
