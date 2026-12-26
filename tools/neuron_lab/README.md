# MobiInfer Neuron Laboratory — Online Agent Toolkit (`tools/neuron_lab/`)

Zero-dependency Python client, function-calling tool schemas, and MCP stdio bridge for running live mechanistic interpretability, activation probing, Logit Lens, MoE router analysis, directional steering, and ablation experiments against an on-device MobiInfer model.

Full HTTP protocol & Rosa UI integration specification: **[`docs/neuron-laboratory-api.md`](../../docs/neuron-laboratory-api.md)**.

## Quick Start

### 1. Connect to the On-Device Model

Over USB:

```sh
adb forward tcp:8080 tcp:8080
```

Or enable **Allow LAN Access** in MobiInfer's Local API settings and connect directly to `http://<phone-ip>:8080`.

### 2. Run a Safe Guarded Ablation Experiment in Python

```python
from client import NeuronLabClient

lab = NeuronLabClient("http://127.0.0.1:8080")

with lab.safe_session():
    print(lab.info()["model"])

    # Inspect per-layer activations + Logit Lens + MoE router telemetry
    probe = lab.probe(
        prompt="The capital of France is",
        capture_residual=True,
        capture_moe_router=True,
        logit_lens_top_k=5,
    )

    # Run a transactional baseline-vs-ablated A/B comparison
    diff = lab.compare(
        prompt="The capital of France is",
        interventions={
            "heads": [{"layer": 12, "heads": [0, 1], "op": "zero"}]
        },
        max_tokens=16,
    )
    print("KL divergence:", diff["diff"]["distribution"]["kl_base_to_abl"])
```

### 3. Attach an Online Agent via MCP

Configure your online agent host with the stdio MCP server:

```json
{
  "mcpServers": {
    "mobiinfer-neuron-lab": {
      "command": "python",
      "args": ["tools/neuron_lab/mcp_server.py"],
      "env": {
        "MOBIINFER_LAB_URL": "http://127.0.0.1:8080"
      }
    }
  }
}
```

### 4. Run Unit Tests

```sh
python -m unittest discover -s tools/neuron_lab -v
```
