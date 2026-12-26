# Neuron Laboratory HTTP API & Rosa Integration Protocol (`/v1/lab/*`)

This document specifies the HTTP JSON protocol exposed by **MobiInfer-Android** (both the in-app Local API server and standalone `llama-server`) for **Rosa's Neuron Laboratory** UI and autonomous **online research agents**.

All live interventions execute as pure GGML operations (`ggml_mul`, `ggml_add`, `ggml_mul_mat`, `ggml_scale`, `ggml_get_rows`) on the target layer's backend buffer type — working natively on **Qualcomm Hexagon HTP (Android NPU)**, **GPU**, and **CPU** with **zero weight reload** and **zero compute-graph overhead when disabled**.

---

## 1. Unified Rosa Architecture & Anti-Freeze Safety Contract

Rosa's Neuron Laboratory unifies **three callers** on top of one shared core engine (`src/llama-neuron-lab.{h,cpp}` + `tools/server/server-lab.{h,cpp}`):

1. **Rosa In-App UI** (`NeuronPanel.kt` / `NeuronLabPanel.kt` via `NeuronProbe.nativeLab` & `NeuronProbe.nativeLabJson`): live FFN neuron capture (`llama_graph_observer`), routed-expert single-neuron ablation, Logit Lens trajectory, MoE router telemetry, causal layer sweeps, and 1-tap Hard Reset.
2. **Rosa In-App Online Agent** (`agent/NeuronTools.kt`, lazy-loaded via `ToolGroups.NEURONS`): lets an online model driving Rosa's agent harness invoke `inspect_neurons`, `compare_neurons`, and `neuron_lab` (including out-of-band `op: "reset"` on `Dispatchers.IO`).
3. **External Online Agents & Desktop Tooling** (`/v1/lab/*` HTTP + `tools/neuron_lab/` Python client & MCP stdio server): lets external research agents connect over USB (`adb forward`) or Wi-Fi LAN.

### KV Preservation & Anti-Freeze Guarantees

1. **Chat KV Preservation (`llama_with_scratch_context`)**:
   - Transactional `/v1/lab/probe`, `/v1/lab/compare`, and `/v1/lab/sweep` calls up to 512 tokens run inside an isolated scratch context sharing the idle owner's MoE expert bank (`preserve_chat_kv: true` by default) — **leaving the user's live chat KV cache intact**.
   - Only persistent interventions (`POST /v1/lab/interventions`, `POST /v1/lab/directions`), prompts exceeding the scratch budget, or `POST /v1/lab/reset` touch the live chat KV cache.
2. **Out-of-band Emergency Reset (`POST /v1/lab/reset` / `neuron_lab(op="reset")`)**:
   - Sets an atomic abort flag immediately on the HTTP/IO thread, interrupting any in-flight `compare` or `sweep` loop within milliseconds.
   - Enqueues a high-priority task to the front of the inference queue that forcefully releases all busy slots, clears all neuron/head/MoE interventions, disables directional projections, clears active probes, and wipes all KV/GDN/recurrent caches.
3. **Watchdog Guardrails**:
   - Every `probe`, `compare`, and `sweep` call enforces a wall-clock `timeout_ms` deadline, a hard `max_tokens` cap, a non-finite (`NaN`/`Inf`) logit detector (`stop_reason: "nan_logits"`), and an n-gram repetition degeneracy detector (`stop_reason: "degeneracy_loop"`).
4. **Transactional Auto-Restore**:
   - `probe`, `compare`, and `sweep` snapshot active interventions & directional projections and restore them via an RAII guard on completion, error, timeout, or abort (`auto_restore: true` by default).
5. **Monotonic State Versioning (`lab_epoch`)**:
   - Every state mutation increments `lab_epoch` so UI panels and agents stay synchronized.

### Authentication & Transport
- Uses the exact same transport and authentication policy as `/v1/chat/completions`:
  - Loopback over USB (`adb forward tcp:8080 tcp:8080`) or LAN Wi-Fi (`http://<device-ip>:8080`).
  - Optional `Authorization: Bearer <API_KEY>` when an API key is configured in MobiInfer Settings.

---

## 2. Endpoints

### `GET /v1/lab/info`
Returns model geometry, supported hook sites, active state summary, and runtime slot status.

**Response (`200 OK`)**:
```json
{
  "api_version": "1.0",
  "lab_epoch": 3,
  "model": {
    "name": "Qwen3.5-35B-A3B",
    "arch": "qwen35moe",
    "n_layer": 40,
    "n_embd": 2048,
    "n_ff": 0,
    "n_head": 16,
    "n_head_kv": 2,
    "n_embd_head": 256,
    "n_vocab": 248320,
    "is_moe": true,
    "n_expert": 256,
    "n_expert_used": 8,
    "n_ff_exp": 512,
    "n_ff_shexp": 512,
    "recurrent_layers": [0, 1, 2, 4, 5, 6]
  },
  "capabilities": {
    "sites": ["residual_post_attn", "residual_post_ffn", "attn_out", "ffn_out", "ffn_hidden"],
    "neuron_ops": ["zero", "scale", "clamp", "add"],
    "head_ops": ["zero", "scale"],
    "expert_ops": ["disable", "force", "bias", "scale_weight"],
    "directional_ablation": true,
    "logit_lens": true,
    "moe_router_telemetry": true,
    "ab_compare": true,
    "causal_sweep": true,
    "hard_reset": true,
    "degeneracy_watchdog": true
  },
  "active": {
    "interventions_active": false,
    "intervention_layers": 0,
    "intervention_bytes": 0,
    "directions": {
      "active": false,
      "scale": 0.0,
      "active_layers": 0,
      "max_rank": 0,
      "bytes": 0,
      "source": "none",
      "layers": []
    }
  },
  "runtime": {
    "n_ctx_slot": 4096,
    "slots_total": 1,
    "slots_busy": 0
  }
}
```

---

### `GET /v1/lab/state`
Returns the full active intervention rules and directional projection layers.

---

### `POST /v1/lab/interventions`
Compiles and activates neuron/channel, attention head, and/or MoE expert interventions.

**Request**:
```json
{
  "mode": "replace",
  "neurons": [
    {
      "layer": 12,
      "site": "residual_post_ffn",
      "op": "clamp",
      "indices": [42, 108],
      "value": 0.0,
      "values": [0.15, -0.22]
    }
  ],
  "heads": [
    { "layer": 7, "heads": [3, 5], "op": "zero" },
    { "layer": 11, "heads": [1], "op": "scale", "scale": 1.5 }
  ],
  "experts": [
    { "layer": 18, "experts": [14, 99], "op": "disable" },
    { "layer": 18, "experts": [7], "op": "force" },
    { "layer": 19, "experts": [22], "op": "scale_weight", "value": 0.25 }
  ]
}
```

- `mode`: `"replace"` (default) replaces all active intervention rules; `"merge"` appends onto existing rules.
- Passing empty arrays `{ "neurons": [], "heads": [], "experts": [] }` with `"mode": "replace"` clears all interventions.
- `indices` / `heads` / `experts`: omit or pass `[]` to target all elements at that layer/site.

---

### `POST /v1/lab/directions`
Live low-rank orthogonal projection steering / directional ablation (`y' = y - (strength * scale) * B (B^T y)`).

**Mode A — In-memory vectors (zero disk I/O)**:
```json
{
  "scale": 1.0,
  "entries": [
    {
      "layer": 12,
      "sublayer": "both",
      "strength": 0.75,
      "orthonormalize": true,
      "vectors": [[0.01, -0.02, "..."]]
    }
  ]
}
```
- `sublayer`: `"attn"`, `"ffn"`, or `"both"`.
- `scale`: any finite float (`0.0` bypasses with zero graph ops; positive ablates the subspace; negative amplifies it).
- `orthonormalize`: runs float64 modified Gram-Schmidt so $B^\top B = I_r$.

**Mode B — Scale-only live update**:
```json
{ "scale": 0.5 }
```

**Mode C — Load on-device `.safetensors` adapter**:
```json
{ "path": "/data/user/0/.../edit.safetensors", "scale": 1.0 }
```

**Mode D — Unload**:
```json
{ "clear": true }
```

---

### `POST /v1/lab/probe`
Runs a single isolated forward pass and returns mechanistic interpretability telemetry for the prompt's final token.

**Request**:
```json
{
  "prompt": "The capital of France is",
  "layers": [0, 4, 8, 12, 16, 20],
  "capture_residual": true,
  "capture_attn_out": true,
  "capture_ffn_out": false,
  "capture_ffn_hidden": false,
  "capture_moe_router": true,
  "top_k_neurons": 16,
  "return_raw_residual": false,
  "logit_lens_top_k": 5,
  "logits_top_k": 10,
  "timeout_ms": 30000
}
```
*(Also accepts `messages` instead of `prompt`, plus optional transactional `interventions` / `directions` overrides with `auto_restore: true`.)*

**Response (`200 OK`)**:
- `tokens`: tokenized prompt (`[{ id, token }]`)
- `final_entropy`, `final_logits_top_k`: next-token distribution
- `activations`: array of per-(layer, site) summaries:
  `{ layer, site, dim, l2_norm, rms, mean, std, max_abs, sparsity_near_zero, top_abs, top_pos, top_neg, raw? }`
- `logit_lens`: array of per-layer unembedded predictions:
  `{ layer, entropy, kl_to_final, top_tokens: [{ id, token, logit, prob }] }`
- `moe_routing`: array of per-layer router telemetry:
  `{ layer, n_expert, router_entropy, selected_experts, selected_weights, top_probs }`

---

### `POST /v1/lab/compare`
Atomic baseline-vs-ablated A/B experiment with quantitative distribution, representation, routing, and behavioral diffs.

**Request**:
```json
{
  "prompt": "The capital of France is",
  "max_tokens": 32,
  "temperature": 0.0,
  "seed": 42,
  "baseline_mode": "clean",
  "degeneracy_guard": true,
  "auto_restore": true,
  "timeout_ms": 60000,
  "probe": {
    "enabled": true,
    "capture_residual": true,
    "capture_moe_router": true,
    "logit_lens_top_k": 3
  },
  "interventions": {
    "heads": [{ "layer": 11, "heads": [2], "op": "zero" }]
  }
}
```

**Response (`200 OK`)**:
- `baseline` & `ablated`: generated `text`, `tokens`, `stop_reason` (`"eos" | "limit" | "degeneracy_loop" | "nan_logits" | "timeout" | "aborted"`), `prefill_ms`, `decode_ms`, `prompt_entropy`, `prompt_top_k`, and optional `activations` / `logit_lens` / `moe_routing`.
- `diff`:
  - `distribution`: `kl_base_to_abl`, `kl_abl_to_base`, `js_divergence`, `l1_prob_shift`, `entropy_base`, `entropy_abl`, `top1_flipped`, `top1_base`, `top1_abl`, `top_promoted`, `top_suppressed`.
  - `residual_drift`: `[{ layer, l2_distance, relative_l2, cosine_sim }]`.
  - `moe_routing_diff`: `[{ layer, jaccard_overlap, expert_flip_rate, baseline_experts, ablated_experts }]`.
  - `behavior`: `exact_match`, `first_divergent_token_idx`, `ablated_degeneracy`, `ablated_nan`.

---

### `POST /v1/lab/sweep`
Runs a clean baseline once, then sweeps an array of candidate `trials`, returning per-trial metrics and a `ranked_by_kl` causal impact leaderboard.

**Request**:
```json
{
  "prompt": "The capital of France is",
  "target_text": " Paris",
  "max_tokens": 0,
  "timeout_ms": 120000,
  "trials": [
    { "label": "L10_attn_zero", "interventions": { "neurons": [{ "layer": 10, "site": "attn_out", "op": "zero" }] } },
    { "label": "L11_attn_zero", "interventions": { "neurons": [{ "layer": 11, "site": "attn_out", "op": "zero" }] } }
  ]
}
```

---

### `POST /v1/lab/reset`
Immediately aborts any running generation/sweep, clears all interventions, disables (or unloads) directional projections, and wipes KV caches.

**Request**:
```json
{ "unload_directions": false }
```

**Response (`200 OK`)**:
```json
{
  "ok": true,
  "lab_epoch": 4,
  "unload_directions": false,
  "cleared_slots": 1
}
```

---

## 3. Recommended Rosa Neuron Laboratory UI Mappings

| Rosa Panel | Primary Endpoint(s) | Key Fields to Render |
| --- | --- | --- |
| **Header & Emergency Reset Pill** | `GET /v1/lab/info`, `POST /v1/lab/reset` | `model.name`, `model.arch`, `lab_epoch`, `active.interventions_active`, 1-click red **Hard Reset** button |
| **Layer & Neuron Heatmap** | `POST /v1/lab/probe` | `activations[].{layer, site, l2_norm, rms, sparsity_near_zero, top_abs}` |
| **Logit Lens Trajectory** | `POST /v1/lab/probe` (`logit_lens_top_k: 5`) | `logit_lens[].{layer, entropy, kl_to_final, top_tokens[0..4]}` |
| **MoE Expert Router Grid** | `POST /v1/lab/probe` (`capture_moe_router: true`) | `moe_routing[].{layer, selected_experts, selected_weights, router_entropy}` |
| **Intervention & Steering Rack** | `POST /v1/lab/interventions`, `POST /v1/lab/directions` | Toggle/slider controls for neurons, attention heads, MoE experts, and live directional projection scale |
| **A/B Ablation Diff Inspector** | `POST /v1/lab/compare` | Side-by-side baseline vs. ablated text, `diff.distribution` (KL/JS/promoted/suppressed), `diff.residual_drift` curve, `diff.moe_routing_diff` |
| **Causal Sweep Explorer** | `POST /v1/lab/sweep` | Horizontal bar chart of `ranked_by_kl` + `target_logit_delta` across layers/heads/experts |
