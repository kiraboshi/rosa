# Build Rosa Agent for Android

[Using Rosa](../README.md) · **English** · [中文](README_zh.md)

The default build installs **Rosa Agent** alongside upstream MobiInfer. The Kotlin namespace and base application ID remain `com.mobiinfer.demo`. Gradle adds `.fork` to the installed application ID and disables the upstream update feed. Models download separately through **Model Management**.

## Build a CPU debug APK

This is the simplest source build for trying the assistant on an ARM64 phone. It omits Hexagon acceleration and image generation. The minimum Android API level is 24. Available memory and storage determine which models you can load.

Use a Linux shell with Git, Python 3, JDK 21, the Android SDK and platform tools. Set `ANDROID_HOME` to the SDK directory, put `sdkmanager` and `adb` on your path, and leave `HEXAGON_SDK_ROOT` unset for this build. These SDK package versions match [Android CI](../.github/workflows/regression.yml).

```sh
sdkmanager "platforms;android-36.1" "build-tools;36.0.0" "ndk;27.0.12077973" "cmake;4.1.2"
git clone https://github.com/kiraboshi/rosa.git
cd rosa/Android-App/MobiInfer-Android
./gradlew -PenableVulkan=false -PnativeBuildJobs=3 :app:assembleDebug
```

Connect an ARM64 device with USB debugging enabled and authorize the computer. Install the debug APK from the same directory.

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Launch **Rosa Agent** and [try your first task](../README.md#get-started). The app starts its own internal server for compatible local chat models. Leave the external **Local API Server** and LAN access off unless you want other clients to use the model.

## Choose a different build

### Reuse native libraries for Kotlin or resource changes

Use the matching upstream release APK and its published checksums as build inputs. The [extraction script](../scripts/dev/extract-prebuilt-natives.py) checks the APK and writes a manifest. Gradle checks the libraries against that manifest before packaging. The native code must match this checkout’s JNI interfaces.

Put the APK and checksum file in the parent directory and start at the repository root.

```sh
python3 scripts/dev/extract-prebuilt-natives.py \
  --apk ../MobiInfer-Android-v0.5.12.apk \
  --sha256sums ../SHA256SUMS \
  --out ../mobiinfer-prebuilt-natives
cd Android-App/MobiInfer-Android
./gradlew -PprebuiltNatives=../../../mobiinfer-prebuilt-natives :app:assembleDebug
```

### Build with Hexagon and image generation

Set `HEXAGON_SDK_ROOT` and `HEXAGON_TOOLS_ROOT` to your Qualcomm SDK and tools directories. The chat engine builds from this repository. Image generation also needs the pinned stable-diffusion.cpp and ggml submodules. Start at the repository root.

```sh
git submodule sync -- third_party/stable-diffusion.cpp
git submodule update --init --checkout -- third_party/stable-diffusion.cpp
git -C third_party/stable-diffusion.cpp submodule sync -- ggml
git -C third_party/stable-diffusion.cpp submodule update --init --checkout -- ggml
cd Android-App/MobiInfer-Android
./gradlew :app:assembleDebug
```

The build applies [image engine patches](../patches/sdcpp) to an isolated copy. For a chat-only debug build, pass `-PskipImageGen=1` to skip image engine compilation.

## Test and explore

Run host JVM tests from `Android-App/MobiInfer-Android` with `./gradlew :app:testDebugUnitTest`. Use the same Gradle properties as your chosen build. Test overlays, permission dialogs and folded or unfolded layouts on Android.

| Area | Source |
| --- | --- |
| Conversation, tool calls and subagents | [Agent runtime](MobiInfer-Android/app/src/main/java/com/mobiinfer/demo/agent) |
| Android actions and consent | [Device tools](MobiInfer-Android/app/src/main/java/com/mobiinfer/demo/agent/device) |
| Skills, plugins and prompts | [Extensions](MobiInfer-Android/app/src/main/java/com/mobiinfer/demo/agent/extend) |
| Panels and the wide-screen layout | [Panel tools](MobiInfer-Android/app/src/main/java/com/mobiinfer/demo/agent/ui) · [Stage and dashboard](MobiInfer-Android/app/src/main/java/com/mobiinfer/demo/monitor) |
| Local model integration | [Native bridge](MobiInfer-Android/app/src/main/cpp) · [Gradle configuration](MobiInfer-Android/app/build.gradle.kts) |
