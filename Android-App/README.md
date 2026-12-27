# Build Rosa Agent for Android

[Using Rosa](../README.md) · **English** · [中文](README_zh.md)

The default build installs **Rosa Agent** as `digital.xingxing.rosa`. Android keeps it separate from upstream MobiInfer and the earlier `com.mobiinfer.demo.fork` build. Chats, settings and downloaded models stay with the old app. The Kotlin namespace remains `com.mobiinfer.demo` for JNI compatibility. Rosa disables the upstream update feed.

## Signed releases

Choose one signed ARM64 APK for Android 7.0 or later from the [release page](https://github.com/kiraboshi/rosa/releases).

- **accelerated** includes CPU inference, Vulkan GPU support, Qualcomm Hexagon NPU support and image generation. Availability depends on the device and drivers.
- **cpu** is the smaller download for CPU inference only.

Both APKs share the same app ID and release certificate. Installing one replaces the other and keeps app data. Debug builds have a different signature. Download your chosen APK and `SHA256SUMS` into the same directory and run `sha256sum --check --ignore-missing SHA256SUMS`. Check that your APK is listed as `OK`.

Starting with 0.5.18, Rosa checks [GitHub Releases](https://github.com/kiraboshi/rosa/releases/latest) at launch, up to once a day. Tap **Check for updates** in the drawer to check immediately. Older versions need a one-time manual upgrade. Debug builds skip GitHub checks. To disable checks when building from source, pass `-PupdateManifestUrl=`.

When a newer stable version is available, tap **Update** to download the same APK variant. Rosa checks the download size, SHA-256, app ID, version, variant and signing certificate. Allow installs from Rosa if prompted, then confirm the update in Android. **Later** postpones the download.

Run [Core CI](../.github/workflows/regression.yml) manually to build and validate both unsigned APKs. The workflow keeps the artifacts for one day. Signing runs only on a version tag push after all required jobs pass.

Maintainers should increment `versionCode` and set `versionName` in `app/build.gradle.kts` for each new version. After merging to `main`, push a tag such as `v0.5.18` matching `versionName`. Core CI checks both APKs for the correct package, version, native libraries and alignment, then signs them and automatically publishes both APKs and their checksums.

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

## Runtime Inspector

In an Agent chat, ask “Use Runtime Inspector to check which model is answering and whether Neuron Laboratory can run. Keep my route unchanged.” Both phone and online agents can inspect the phone. The online provider receives the tool results the agent uses.

The agent can use `load_tools` with `{"group":"introspection"}`. Open the engine dashboard to see recent trace steps for the displayed conversation.

| Tool | What it reports |
| --- | --- |
| `inspect_app` | Discover Control API components or pass a `component` to read live state. Set `watchMs` from 1 to 3000 to sample twice and see the previous values of changed fields. |
| `inspect_timeline` | Recent app events alongside the current chat's trace. Run offsets in milliseconds are relative to `startedAtMs`. App events have wall-clock `atMs` and may reflect unrelated activity. |
| `inspect_context` | Latest model request in the chosen run, with message sizes by role, system prompt and memory counts, tool groups, compactions, input, output and cache usage when reported. Use `trace` to select a previous run. |
| `runtime_state` | Current executing route, configured route, selected and loaded phone models, recent engine states, expert cache and laboratory readiness |
| `inspect_config` | Installed version, backend, context, memory limits and tool groups |
| `inspect_capability` | Registration, group, availability and schema for a named `tool`. Consent checks still apply when the tool runs. |
| `inspect_request` and `inspect_error` | Run events or just failures. Use `trace` with `latest`, `previous` or a returned ID. The active run counts as latest. |
| `compare_runs` | The last two completed runs in the chat, including elapsed time, token counts and tool failures |
| `inspect_source` | Packaged Kotlin and selected C++ sources. Use mode `list`, `read` with `file` and one-based `line`, or `search`, `symbol` and `callers` with `query`. Matches are lexical and cover selected files only. |

Traces are held in memory for up to 16 agent runs with 96 events each. Timings are milliseconds from the start of the run. Counts can be absent if the provider did not report them. Traces omit message bodies, arguments and result text. Engine state is shared across the app. Panels using `mobi.subscribe` receive recent steps in `feed.trace` and engine transitions in `feed.inspector.lifecycle` and recent app events in `feed.inspector.timeline`. Authenticated control clients can read `GET /v1/agent/trace?conversation=ID&limit=20`.

### Controlled experiments

In Agent mode, try “Load introspection and experiments. Run a live tool overhead experiment for introspection, then verify the restored tool size with inspect_context.” Both online and phone models can do this.

Use `load_tools` with `{"group":"experiments"}`. The `run_experiment` tool defaults to a preview with no model calls. For live measurements choose one of these requests.

| Request | What changes during the middle call |
| --- | --- |
| `{"kind":"tool_overhead","group":"introspection","mode":"live"}` | Omit only the named group's tool definitions. Load that group first. The test holds the other definitions, including load_tools, constant. |
| `{"kind":"prompt_size","mode":"live"}` | Add 896 characters of fixed synthetic text while keeping the tool definitions identical. |

After confirmation, the current model receives a baseline, a variant and the restored baseline. Each uses a short synthetic prompt and the offered tool definitions, including any active plugin schemas. Each call requests at most eight output tokens. No chat transcript, memory or system instructions are copied into the probes. Responses are discarded and proposed actions never run.

Only a private request changes. The override is removed even on cancellation, timeout or failure. No preferences, routes or chat tools are edited. The experiment stops if its target or offered tools change. There is no fallback. A live test can affect caches, telemetry, memory usage and online charges. These effects persist. The time limit for all three probes is three minutes after approval.

The result shows tool JSON character counts, input, output and cache tokens when reported, time to first delta and elapsed time. The token difference is withheld when baseline token counts are missing or disagree. Timing is descriptive because cache warmth varies. `inspect_request` records experiment phases including rollback. `inspect_context` measures the ordinary agent request and can confirm its tools are unchanged afterward.

### Investigate app behavior

Try “Use the Control API map to check which services are running. Compare two readings of device memory one second apart. Show the current request cost and check the timeline for recent exits.”

The app and the authenticated `GET /v1/inspect` endpoint share the same filtered Control API readers. Agent inspection works with the HTTP listener off. Neither route through this map can dispatch arbitrary requests, change permissions or read drafts, raw logs, chat text or credentials. An online provider can see the summaries used by its agent.

- Choose a component from `engine`, `cache`, `device`, `models`, `services`, `api`, `settings`, `permissions`, `rules`, `screen`, `agent`, `context` and `timeline`. Follow the returned source with `inspect_source`. For example, query `GET /v1/inspect?component=device&watchMs=1000`.
- Use `GET /v1/agent/context?conversation=ID&trace=latest` for the last request. Character counts describe the agent request before provider formatting. Savings from omitting a group measure tool JSON characters only. They do not predict token savings or change the request. A first delta can be a tool call or reasoning before visible text.
- Use `GET /v1/timeline?limit=16` to read the app-wide history. Up to 64 timestamped event types and numeric values are kept in app-private, non-backed-up storage. They include engine loads, lifecycle and memory callbacks, service activity (1 for active, 0 for inactive) and recent Android process exits on Android 11 or later. Exit values are Android reason codes. Writes are batched and the latest events may be lost on sudden termination.

To test the local model from either route, load group `neurons`. If the selected model is installed but unloaded, `prepare_neuron_lab` requests permission to load it. If the loaded model has a capture session but fails the native info check, `prepare_neuron_lab` can request a reload that clears the live local context. Run `neuron_lab` with `{"op":"info"}`, then `{"op":"probe","payload":{"prompt":"The capital of France is","logits_top_k":3}}`. Use short raw prompts for isolated experiments. Reset, persistent changes and experiments that may clear live context can require approval.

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
