<div align="center">
  <img src="Android-App/MobiInfer-Android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.webp" width="72" height="72" alt="" />
  <h1>Rosa</h1>
  <p><strong>An Android assistant that can work across your apps.</strong></p>
</div>

**English** · [中文](README_zh.md) · [Build and install](Android-App/README.md) · [Agent source](Android-App/MobiInfer-Android/app/src/main/java/com/mobiinfer/demo/agent)

Rosa can run a language model on your phone, use Android tools with your permission, and keep working while you switch apps. You can also choose an online model for an individual conversation.

Imagine you’re booking a train. Open the assistant bubble over the timetable and ask **“Which afternoons am I free next week?”** Allow calendar access once. Open the **Assistant** conversation in Rosa and ask for a panel showing the free slots. On an unfolded phone, tap **Open in stage** to keep that panel beside the chat while you compare departures.

## Get started

1. [Build and install this fork](Android-App/README.md). Look for **Rosa Agent** in the launcher. The upstream MobiInfer APK installs a different app.
2. In **Model Management**, download and load a chat model that fits your phone. For an online conversation, configure **Settings → Online model** with an OpenAI-compatible endpoint, model name and API key, then tap **Online** in the chat.
3. Turn on **Agent** and type `/tools` to see what Rosa can use. If the switch is dimmed, wait for a local chat model with tool support to finish loading or switch the conversation online. Image generation and speech models have their own modes.
4. Try **“Show my battery level and the model answering this chat in a small panel.”** Then ask Rosa to update the panel. You can send a follow-up while Rosa works. It reads queued instructions after the current step.

## One task, several ways to follow it

| Where | What you can do |
| --- | --- |
| **Chat** | Ask a question, attach an image for a vision model, or let the agent use several tools in sequence. Follow the calls and results in the conversation. |
| **Stage** | On a wide foldable or tablet, keep an interactive panel next to chat. Follow the current run and tap a step to find its result in chat. |
| **Assistant bubble** | Allow Rosa to appear over other apps. The bubble keeps its own conversation, saved as **Assistant** in history. Tap it to give Rosa a task or answer a question. |
| **Model dashboard** | Tap the model indicator to inspect context usage, generation speed and cache activity while the model is working. |

## What Rosa can access

Rosa asks before using a protected capability. Choose **Allow once**, **Always allow** where available, or **Don’t allow**. Android may also show its own permission dialog. Review those choices in **Permissions & access**.

- **Everyday tasks.** Open apps, start timers, check the calendar, write a file in Rosa’s workspace or prepare text for the Android share sheet.
- **Personal information.** Separate tools can read texts, call history and notifications if you grant access. Notification history starts when you enable notification access.
- **Screen control.** The optional **Rosa Agent control** accessibility service lets Rosa inspect the screen, tap, type and swipe. Use **Stop** to interrupt control. Shell commands require Shizuku and separate authorization.
- **Memory.** Ask Rosa to remember a preference across chats. Recent memories become part of the model’s context. Review or remove them under **Permissions & access → Memory** without deleting your chats.

### What leaves the phone?

Local inference runs on the device. **Online** sends the selected conversation, including context supplied to the model, to your configured provider. Rosa labels online replies and can fall back to a loaded phone model if the provider is unavailable.

Tools can use the network independently of the chat model. Web search sends a query, plugins can make HTTP requests, and optional OpenRouter evaluation sends the content a decision rule needs to judge. Check the requested access before sharing sensitive information.

### Compare options in Stage

On a tablet or unfolded phone, tap **Compare options** beside a completed reply. Rosa turns two to four alternatives into selectable cards. Select one and tap **Add to draft** to append its name without sending. After another reply, tap **Update from latest reply** to rebuild the comparison. **Close** brings back the activity monitor.

Comparisons use a local decision model or an available local chat server by default. In **Settings → Online model**, **Create comparisons online** and **Update comparisons online** are independent and both start off. When enabled, the corresponding button says **Compare online** or **Update online**. Tapping it can send up to the last 2,400 characters of the visible reply to the configured provider, even in a local chat. The chat route stays unchanged. Rosa checks online permission and tries a local model if the online request is unavailable or unusable.

## Teach Rosa a routine

A **skill** gives Rosa reusable instructions. A **plugin** adds tools written in JavaScript and run in QuickJS. A **decision rule** watches for an event and can act on it. Try asking **“When a tool fails, tell me.”** Rosa shows you the rule before saving it. You can test or disable it in **Permissions & access**.

### Reply choices

Turn on **Permissions & access → Decisions → Reply choices** to see two to four buttons when Rosa ends a reply with a choice. For example, “Would you prefer a summary or a table?” offers **a summary** and **a table**. Tap one to add it to the end of your draft. You can edit it before sending.

Rosa takes the options from the answer and asks a model on this phone to check the ending, even when the conversation uses an online model. If the local model is unavailable or unsure, the reply stays as it is. The buttons are temporary and do not become part of the conversation history.

### Chat recovery

To get help when an agent tool gets stuck, enable **Permissions & access → Decisions → Chat recovery**. After two consecutive timeouts, connection failures or read/write failures on the same target, Rosa can suggest pasting the missing text or trying another approach. The suggestion appears under the failed tool call. It may arrive after the run finishes if the local model is busy.

Choose **Why this?** to see what triggered the suggestion or to turn off chat recovery. **Open composer** keeps your draft and leaves sending to you. **Dismiss** hides just this suggestion. Recovery uses a short excerpt of your request and tool failure details on this phone, even if other decision rules use OpenRouter. If no local model is available, the chat continues without a suggestion.

## Chat commands

| Command | Effect |
| --- | --- |
| `/tools` | List tools and groups available in this conversation. |
| `/online` | Switch this conversation between the phone and the configured online model. |
| `/compact` | Summarize earlier turns before the next reply. |
| `/reload` | Reload plugins. |
| `/new` | Start a fresh conversation. |
| `/help` | Show the command list. |

## Inside the project

Rosa is a fork of MobiInfer Android. Its [agent runtime](Android-App/MobiInfer-Android/app/src/main/java/com/mobiinfer/demo/agent/AgentRuntimeProvider.kt) connects a Pi-style tool loop to the phone’s inference engine and optional online models. The [Android guide](Android-App/README.md) covers build options, tests and the native libraries. The [control endpoint](Android-App/MobiInfer-Android/app/src/main/java/com/mobiinfer/demo/control) is a separate, token-protected interface for local automation. It listens on loopback and is off by default.

Rosa builds on [MobiInfer Android](https://github.com/IPADS-SAI/Mobiinfer-Android), [llama.cpp](https://github.com/ggml-org/llama.cpp), [llama.cpp-omni](https://github.com/OpenBMB/llama.cpp-omni), [MiniCPM-V-Apps](https://github.com/OpenBMB/MiniCPM-V-Apps) and the [Qualcomm Snapdragon Toolchain](https://github.com/snapdragon-toolchain).

See the [license and additional commercial terms](LICENSE) and [third-party notices](THIRD_PARTY_NOTICES.md).
