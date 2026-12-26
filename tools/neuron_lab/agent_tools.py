"""Function-calling tool definitions & dispatcher for autonomous online ablation agents.

Provides OpenAI-compatible and Anthropic-compatible tool schemas so an online primary
agent can inspect, intervene, compare, sweep, extract contrastive directions, and hard-reset
an on-device MobiInfer model without ever risking mid-inference freezing.
"""

from __future__ import annotations

from typing import Any, Dict, List

from client import NeuronLabClient

RAW_TOOLS: List[Dict[str, Any]] = [
    {
        "name": "lab_info",
        "description": (
            "Inspect the on-device model architecture (layers, hidden dim, attention heads, "
            "MoE experts, recurrent/GDN layers), supported hook sites, active interventions, "
            "and current lab_epoch."
        ),
        "parameters": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "lab_get_state",
        "description": "Read the full currently active neuron/head/expert interventions and directional projections.",
        "parameters": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "lab_probe",
        "description": (
            "Run a forward pass on the on-device model to inspect per-layer activation statistics "
            "(L2 norm, RMS, sparsity, top-k active neurons), Logit Lens intermediate token predictions, "
            "and MoE router telemetry (selected experts, weights, entropy). Optionally apply a "
            "transactional inline intervention that auto-restores after the probe."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "prompt": {"type": "string", "description": "Raw text prompt to evaluate."},
                "messages": {
                    "type": "array",
                    "description": "Optional OpenAI chat messages array (formatted via model chat template).",
                    "items": {"type": "object"},
                },
                "layers": {
                    "type": "array",
                    "items": {"type": "integer"},
                    "description": "Specific layer indices to capture (omit for all layers).",
                },
                "capture_residual": {"type": "boolean", "default": True},
                "capture_attn_out": {"type": "boolean", "default": False},
                "capture_ffn_out": {"type": "boolean", "default": False},
                "capture_ffn_hidden": {"type": "boolean", "default": False},
                "capture_moe_router": {"type": "boolean", "default": False},
                "top_k_neurons": {"type": "integer", "default": 16},
                "logit_lens_top_k": {
                    "type": "integer",
                    "default": 5,
                    "description": "If > 0, project each captured layer residual through output_norm + LM head.",
                },
                "logits_top_k": {"type": "integer", "default": 10},
                "interventions": {"type": "object", "description": "Optional inline transactional interventions."},
                "directions": {"type": "object", "description": "Optional inline directional projection override."},
            },
        },
    },
    {
        "name": "lab_set_interventions",
        "description": (
            "Set persistent live neuron/channel, attention head, or MoE expert interventions on the "
            "on-device model (compiled to pure GGML backend tensors with zero weight reload). "
            "Clears KV caches automatically."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "mode": {"type": "string", "enum": ["replace", "merge"], "default": "replace"},
                "neurons": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "layer": {"type": "integer"},
                            "site": {
                                "type": "string",
                                "enum": [
                                    "residual_post_attn",
                                    "residual_post_ffn",
                                    "attn_out",
                                    "ffn_out",
                                    "ffn_hidden",
                                ],
                            },
                            "op": {"type": "string", "enum": ["zero", "scale", "clamp", "add"]},
                            "indices": {"type": "array", "items": {"type": "integer"}},
                            "value": {"type": "number", "default": 0.0},
                            "values": {"type": "array", "items": {"type": "number"}},
                        },
                        "required": ["layer", "site", "op"],
                    },
                },
                "heads": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "layer": {"type": "integer"},
                            "heads": {"type": "array", "items": {"type": "integer"}},
                            "op": {"type": "string", "enum": ["zero", "scale"], "default": "zero"},
                            "scale": {"type": "number", "default": 0.0},
                        },
                        "required": ["layer"],
                    },
                },
                "experts": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "layer": {"type": "integer"},
                            "experts": {"type": "array", "items": {"type": "integer"}},
                            "op": {"type": "string", "enum": ["disable", "force", "bias", "scale_weight"]},
                            "value": {"type": "number", "default": 0.0},
                        },
                        "required": ["layer", "op"],
                    },
                },
            },
        },
    },
    {
        "name": "lab_set_directions",
        "description": (
            "Apply or scale live low-rank orthogonal residual projections (y' = y - s*scale*B*(B^T y)) "
            "via llama_residual_proj. Supports scale-only updates, on-device .safetensors paths, "
            "in-memory direction vectors, or clearing."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "scale": {"type": "number", "default": 1.0},
                "clear": {"type": "boolean", "default": False},
                "path": {"type": "string"},
                "entries": {"type": "array", "items": {"type": "object"}},
            },
        },
    },
    {
        "name": "lab_compare",
        "description": (
            "Run an atomic, watchdog-guarded A/B experiment comparing the clean baseline against "
            "a candidate intervention/direction on the exact same prompt and seed. Returns full "
            "KL/JS divergence, top promoted/suppressed tokens, per-layer residual cosine drift, "
            "MoE routing flip rates, generated texts, and degeneracy-loop flags, and automatically "
            "restores the model state afterward."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "prompt": {"type": "string"},
                "messages": {"type": "array", "items": {"type": "object"}},
                "interventions": {"type": "object"},
                "directions": {"type": "object"},
                "max_tokens": {"type": "integer", "default": 48},
                "temperature": {"type": "number", "default": 0.0},
                "seed": {"type": "integer", "default": 42},
                "probe": {"type": "object"},
                "degeneracy_guard": {"type": "boolean", "default": True},
                "auto_restore": {"type": "boolean", "default": True},
                "timeout_ms": {"type": "integer", "default": 60000},
            },
        },
    },
    {
        "name": "lab_sweep",
        "description": (
            "Run a fast multi-trial causal sweep (e.g. ablating each layer, attention head, or "
            "MoE expert in turn) on one prompt and rank all trials by KL divergence and target "
            "token logit delta. Automatically restores clean state after the sweep."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "prompt": {"type": "string"},
                "messages": {"type": "array", "items": {"type": "object"}},
                "trials": {"type": "array", "items": {"type": "object"}},
                "max_tokens": {"type": "integer", "default": 0},
                "target_text": {"type": "string"},
                "target_token_id": {"type": "integer"},
                "timeout_ms": {"type": "integer", "default": 120000},
            },
            "required": ["trials"],
        },
    },
    {
        "name": "lab_extract_contrastive_direction",
        "description": (
            "Discover a live steering/ablation direction directly on the on-device model by probing "
            "contrasting positive vs. negative prompts, computing reference-orthogonalized unit "
            "vectors per layer, and optionally activating them immediately via llama_residual_proj."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "positive_prompts": {"type": "array", "items": {"type": "string"}},
                "negative_prompts": {"type": "array", "items": {"type": "string"}},
                "layers": {"type": "array", "items": {"type": "integer"}},
                "reference_orthogonal": {"type": "boolean", "default": True},
                "sublayer": {"type": "string", "enum": ["attn", "ffn", "both"], "default": "both"},
                "strength": {"type": "number", "default": 1.0},
                "apply_scale": {
                    "type": "number",
                    "description": "If provided (non-null), immediately load the extracted direction at this scale.",
                },
            },
            "required": ["positive_prompts", "negative_prompts"],
        },
    },
    {
        "name": "lab_reset",
        "description": (
            "Emergency and routine hard reset: immediately aborts any in-flight generation or "
            "sweep on the device, clears all neuron/head/expert ablations, disables directional "
            "projections, and wipes KV/recurrent caches."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "unload_directions": {"type": "boolean", "default": False},
            },
        },
    },
]

OPENAI_TOOLS: List[Dict[str, Any]] = [
    {"type": "function", "function": tool} for tool in RAW_TOOLS
]

ANTHROPIC_TOOLS: List[Dict[str, Any]] = [
    {
        "name": tool["name"],
        "description": tool["description"],
        "input_schema": tool["parameters"],
    }
    for tool in RAW_TOOLS
]


def dispatch_tool_call(client: NeuronLabClient, name: str, arguments: Dict[str, Any]) -> Dict[str, Any]:
    """Execute a tool call from an online agent against a NeuronLabClient."""
    args = dict(arguments or {})

    if name == "lab_info":
        return client.info()
    if name == "lab_get_state":
        return client.state()
    if name == "lab_probe":
        return client.probe(**args)
    if name == "lab_set_interventions":
        return client.set_interventions(**args)
    if name == "lab_set_directions":
        return client.set_directions(**args)
    if name == "lab_compare":
        return client.compare(**args)
    if name == "lab_sweep":
        return client.sweep(**args)
    if name == "lab_reset":
        return client.reset(**args)
    if name == "lab_extract_contrastive_direction":
        apply_scale = args.pop("apply_scale", None)
        entries = client.extract_contrastive_direction(**args)
        result: Dict[str, Any] = {
            "n_layers": len(entries),
            "layers": [e["layer"] for e in entries],
            "sublayer": entries[0]["sublayer"] if entries else args.get("sublayer", "both"),
        }
        if apply_scale is not None:
            result["applied"] = client.set_directions(entries=entries, scale=float(apply_scale))
        return result

    raise ValueError(f"Unknown Neuron Laboratory tool: {name}")
