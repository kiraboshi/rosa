# Build Rosa Agent for Android

[Using Rosa](../README.md) · **English** · [中文](README_zh.md)

The default build installs **Rosa Agent** as `digital.xingxing.rosa`. Android keeps it separate from upstream MobiInfer and the earlier `com.mobiinfer.demo.fork` build. Chats, settings and downloaded models stay with the old app. The Kotlin namespace remains `com.mobiinfer.demo` for JNI compatibility. Rosa disables the upstream update feed.

## Signed releases

Choose one signed ARM64 APK for Android 7.0 or later from the [release page](https://github.com/kiraboshi/rosa/releases).

- **accelerated** includes CPU inference, Vulkan GPU support, Qualcomm Hexagon NPU support and image generation. Availability depends on the device and drivers.
- **cpu** is the smaller download for CPU inference only.

Both APKs share the same app ID and release certificate. Installing one replaces the other and keeps app data. Debug builds have a different signature. Download your chosen APK and `SHA256SUMS` into the same directory and run `sha256sum --check --ignore-missing SHA256SUMS`. Check that your APK is listed as `OK`.

Run [Core CI](../.github/workflows/regression.yml) manually to build and validate both unsigned APKs. The workflow keeps the artifacts for one day. Signing runs only on a version tag push after all required jobs pass.

Maintainers should increment `versionCode` and set `versionName` in `app/build.gradle.kts` for each new version. After merging to `main`, push a tag such as `v0.5.12` matching `versionName`. Core CI checks both APKs for the correct package, version, native libraries and alignment, then signs them and creates one draft with both APKs and their checksums. Review the assets and notes in GitHub Releases before publishing.

The `rosa-release` GitHub environment allows version tags only. Its secrets are `ROSA_KEYSTORE_BASE64` (a base64-encoded PKCS12 store with alias `rosa`) and `ROSA_KEYSTORE_PASSWORD` (also used for the key). Set the environment variable `ROSA_CERT_SHA256` to the certificate's lowercase SHA-256 digest without separators. Keep the signing key and recovery details backed up outside the repository.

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

## Inspect feed-forward neurons

Load a local model, tap the engine status pill in chat, and choose **Neuron analysis → Capture step**. If the model is idle, close the dashboard, send a local message and reopen it. The next single-sequence inference step on the main model supplies the sample. A prompt batch, speculative verification or a local API request can supply that step, so the sample may differ from the last token displayed in chat.

Choose a layer and, where available, a routed slot. The dashboard shows the last token row of each supported gated activation before the down projection. The bars rank up to eight nonzero values by magnitude. Negative values extend left, positive values right. Enter a zero-based neuron index to see its signed value. RMS includes zeros and excludes non-finite values. A slot is a routing position for that row and can refer to a different expert on another step.

Capture may briefly slow inference. It keeps one snapshot in memory, capped at 4 MiB, with no prompt text. **Clear** discards the displayed snapshot. Capture requires a native build with the observer and a model that exposes supported SwiGLU, GEGLU or ReGLU tensors. Online models cannot supply these activations.

### Neuron Laboratory

With the local model idle, open **Neuron analysis → Neuron Laboratory**. Enter a short completion prompt such as `The capital of France is` and tap **Inspect prompt**. The lab accepts up to 64 tokens including any automatic special tokens. It uses the raw text without a chat template, conversation history, images or tools.

1. Select a layer and, when present, a routed slot. Tap a ranked neuron or enter its index.
2. Choose **Disconnect** (zero), **Attenuate** (half), **Amplify** (double) or **Invert** (reverse the sign), then tap **Set change**. Add up to eight changes. Setting the same neuron again replaces its previous setting.
3. Tap **Compare both runs**. Each run starts with a fresh context and the same weights. The modified run changes the selected activations before the down projection on the **last prompt token only**. Earlier prompt tokens and subsequent decoding steps receive no direct intervention. If a selected slot routes to a different expert between runs, try changing just one layer.
4. Use **Restore** to remove one change or **Restore all** to clear the plan. Editing the prompt or leaving the lab clears the experiment.

Both runs continue greedily for up to eight tokens. Identical text can still hide a shift in next-token probabilities. The table includes both winning tokens and the largest probability changes. Total variation distance measures the shift across the entire vocabulary, from 0% for identical distributions to 100% for disjoint ones. Layer bars show the root-mean-square difference in the last prompt row of available block outputs, scaled to the largest difference. These are measurements for this prompt, not a general interpretation of a neuron.

The lab uses the loaded local weights without modifying the model file or the chat cache. With streamed experts the experiment runs on the inference worker only when all slots are idle. Experiments occupy that worker until they finish. Rebuild the native libraries to enable this support.

### Agent tools

In an Agent conversation, try asking “Inspect the strongest neuron for ‘The capital of France is’, switch it off for one comparison, and show me which next-token probabilities changed.”

The agent can call `load_tools` with `{"group":"neurons"}`. The tools stay available in that conversation.

- `inspect_neurons` takes a raw `prompt` and optional `layer`, `slot` and `index`. It reports the strongest captured row matching the filters, its signed top activations and a model session number. Use slot `-1` to select a dense or shared row.
- `compare_neurons` takes the same `prompt`, the returned `session` and one to eight distinct `changes`. Each change has a `layer`, `index`, optional routed `slot` and a `gain` of `off`, `half`, `double` or `invert`. It reports both completions, next-token probabilities, total variation, actual activation changes and up to eight layers with the largest RMS differences. Inspect again if the model reloads.

The tools always measure the loaded local model. They evaluate the supplied prompt separately from the agent’s ongoing generation. Tool arguments and results become part of the conversation and can reach the configured provider in an online chat.
