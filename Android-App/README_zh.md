# 构建安卓版 Rosa 智能体

[English](README.md) · **中文** · [使用 Rosa](../README_zh.md)

默认构建的 **Rosa 智能体** 使用应用 ID `digital.xingxing.rosa`，可与上游 MobiInfer 和旧版 `com.mobiinfer.demo.fork` 并存。聊天记录、设置和已下载的模型保留在旧应用中。为兼容 JNI，Kotlin 命名空间仍为 `com.mobiinfer.demo`。该版本不使用上游自动更新服务。

## 签名发布

从[发布页](https://github.com/kiraboshi/rosa/releases)选择一个适用于 Android 7.0 及以上版本的 ARM64 签名安装包。

- **accelerated** 包含 CPU 推理、Vulkan GPU 加速、Qualcomm Hexagon NPU 加速和图像生成功能。实际可用功能取决于设备和驱动。
- **cpu** 仅支持 CPU 推理，安装包较小。

两个安装包使用相同的应用 ID 和签名，切换版本时会覆盖安装并保留应用数据。调试版使用不同的签名。将所选 APK 和 `SHA256SUMS` 放在同一目录，运行 `sha256sum --check --ignore-missing SHA256SUMS`，确认该 APK 的校验结果为 `OK`。

手动运行 Core CI 可构建并校验两个未签名的 APK，产物保留一天。仅推送版本标签且所有必要检查通过后才会签名。

从 0.5.18 起，Rosa 启动时会检查 [GitHub Releases](https://github.com/kiraboshi/rosa/releases/latest)，每天最多自动检查一次。也可以在侧栏点**检查更新**。旧版需先手动升级一次。调试版跳过 GitHub 检查。自行构建时可传入 `-PupdateManifestUrl=` 关闭检查。

有新版时，点**更新**即可下载与当前安装包类型相同的稳定版。Rosa 会校验文件大小、SHA-256、应用 ID、版本、安装包类型及签名证书。如有提示，请允许 Rosa 安装应用，再在 Android 中确认更新。也可稍后再下载。

维护者发布新版本时，请在 `app/build.gradle.kts` 中递增 `versionCode`，更新 `versionName`，合并到 `main` 后再推送与版本号匹配的标签（例如 `v0.5.18`）。[Core CI](../.github/workflows/regression.yml) 会运行测试、校验并签名两个 APK，自动发布两个安装包及其校验和。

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
