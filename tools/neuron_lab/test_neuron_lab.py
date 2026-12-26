"""Unit tests for MobiInfer Neuron Laboratory Python client, agent tools, and MCP server."""

from __future__ import annotations

import http.server
import json
import math
import os
import sys
import threading
import unittest
from typing import Any, Dict, List, Tuple

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from agent_tools import ANTHROPIC_TOOLS, OPENAI_TOOLS, RAW_TOOLS, dispatch_tool_call
from client import NeuronLabClient, NeuronLabError
from mcp_server import handle_jsonrpc_message


class _MockLabState:
    def __init__(self) -> None:
        self.epoch = 1
        self.requests: List[Tuple[str, str, Dict[str, Any], str]] = []
        self.interventions: Dict[str, Any] = {"neurons": [], "heads": [], "experts": []}
        self.directions: Dict[str, Any] = {"active": False, "scale": 0.0, "entries": []}
        self.reset_calls = 0
        self.expected_key = "test-secret"


def _make_handler(state: _MockLabState):
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

        def _check_auth(self) -> bool:
            auth = self.headers.get("Authorization", "")
            if state.expected_key and auth != f"Bearer {state.expected_key}":
                self.send_response(401)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({"error": {"message": "Unauthorized"}}).encode())
                return False
            return True

        def _send_json(self, code: int, obj: Dict[str, Any]) -> None:
            raw = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self) -> None:  # noqa: N802
            if not self._check_auth():
                return
            state.requests.append(("GET", self.path, {}, self.headers.get("Authorization", "")))
            if self.path == "/v1/lab/info":
                self._send_json(
                    200,
                    {
                        "api_version": "1.0",
                        "lab_epoch": state.epoch,
                        "model": {
                            "name": "Qwen3.5-35B-A3B",
                            "arch": "qwen35moe",
                            "n_layer": 4,
                            "n_embd": 4,
                            "n_head": 2,
                            "n_expert": 4,
                            "n_expert_used": 2,
                        },
                    },
                )
            elif self.path == "/v1/lab/state":
                self._send_json(
                    200,
                    {
                        "lab_epoch": state.epoch,
                        "interventions": {"active": bool(state.interventions["neurons"]), "rules": state.interventions},
                        "directions": state.directions,
                    },
                )
            else:
                self._send_json(404, {"error": "not found"})

        def do_POST(self) -> None:  # noqa: N802
            if not self._check_auth():
                return
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
            state.requests.append(("POST", self.path, body, self.headers.get("Authorization", "")))

            if self.path == "/v1/lab/interventions":
                state.interventions = {
                    "neurons": body.get("neurons", []),
                    "heads": body.get("heads", []),
                    "experts": body.get("experts", []),
                }
                state.epoch += 1
                self._send_json(200, {"ok": True, "lab_epoch": state.epoch, "rules": state.interventions})
            elif self.path == "/v1/lab/directions":
                state.directions = {
                    "active": body.get("scale", 0.0) != 0.0 and not body.get("clear", False),
                    "scale": 0.0 if body.get("clear", False) else body.get("scale", 1.0),
                    "entries": body.get("entries", []),
                }
                state.epoch += 1
                self._send_json(200, {"ok": True, "lab_epoch": state.epoch, "directions": state.directions})
            elif self.path == "/v1/lab/probe":
                prompt = body.get("prompt", "")
                # Deterministic distinct residuals for positive vs negative contrastive prompts
                vec = [3.0, 4.0, 0.0, 0.0] if "verbose" in prompt else [1.0, 0.0, 0.0, 0.0]
                layers = body.get("layers") or [0, 1]
                acts = [
                    {
                        "layer": il,
                        "site": "residual_post_ffn",
                        "dim": 4,
                        "l2_norm": math.sqrt(sum(x * x for x in vec)),
                        "raw": vec,
                    }
                    for il in layers
                ]
                self._send_json(200, {"lab_epoch": state.epoch, "activations": acts, "logit_lens": [], "moe_routing": []})
            elif self.path == "/v1/lab/compare":
                self._send_json(
                    200,
                    {
                        "lab_epoch": state.epoch,
                        "auto_restore": body.get("auto_restore", True),
                        "baseline": {"text": "Paris", "stop_reason": "eos"},
                        "ablated": {"text": "Lyon", "stop_reason": "eos"},
                        "diff": {"distribution": {"kl_base_to_abl": 1.42, "top1_flipped": True}},
                    },
                )
            elif self.path == "/v1/lab/sweep":
                trials = body.get("trials", [])
                rows = [{"index": i, "label": t["label"], "ok": True, "kl_base_to_abl": float(i + 1) * 0.1} for i, t in enumerate(trials)]
                self._send_json(200, {"lab_epoch": state.epoch, "trials": rows, "ranked_by_kl": list(reversed(rows))})
            elif self.path == "/v1/lab/reset":
                state.reset_calls += 1
                state.interventions = {"neurons": [], "heads": [], "experts": []}
                state.directions["active"] = False
                state.directions["scale"] = 0.0
                state.epoch += 1
                self._send_json(200, {"ok": True, "lab_epoch": state.epoch, "cleared_slots": 1})
            else:
                self._send_json(404, {"error": "not found"})

    return Handler


class NeuronLabClientTests(unittest.TestCase):
    def setUp(self) -> None:
        self.state = _MockLabState()
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _make_handler(self.state))
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.client = NeuronLabClient(f"http://127.0.0.1:{self.port}", api_key="test-secret")

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2.0)

    def test_auth_rejected_on_bad_key(self) -> None:
        bad = NeuronLabClient(f"http://127.0.0.1:{self.port}", api_key="wrong")
        with self.assertRaises(NeuronLabError) as ctx:
            bad.info()
        self.assertEqual(ctx.exception.status_code, 401)

    def test_safe_session_always_resets_even_on_exception(self) -> None:
        with self.assertRaises(RuntimeError):
            with self.client.safe_session():
                self.client.set_interventions(neurons=[{"layer": 0, "site": "attn_out", "op": "zero"}])
                raise RuntimeError("simulated agent crash")
        self.assertEqual(self.state.reset_calls, 1)
        self.assertEqual(self.state.interventions["neurons"], [])

    def test_extract_contrastive_direction_reference_orthogonal(self) -> None:
        # mu_pos = [3, 4, 0, 0], mu_neg = [1, 0, 0, 0]
        # reference_orthogonal removes component along mu_neg -> [0, 4, 0, 0] -> unit [0, 1, 0, 0]
        entries = self.client.extract_contrastive_direction(
            positive_prompts=["verbose prompt"],
            negative_prompts=["concise prompt"],
            layers=[0, 1],
            reference_orthogonal=True,
        )
        self.assertEqual(len(entries), 2)
        u = entries[0]["vectors"][0]
        self.assertAlmostEqual(u[0], 0.0, places=6)
        self.assertAlmostEqual(u[1], 1.0, places=6)
        self.assertAlmostEqual(sum(x * x for x in u), 1.0, places=6)

    def test_sweep_helpers(self) -> None:
        r1 = self.client.layer_ablation_sweep("hi", [0, 1])
        self.assertEqual(len(r1["trials"]), 2)
        r2 = self.client.head_ablation_sweep("hi", layer=1)
        self.assertEqual(len(r2["trials"]), 2)
        r3 = self.client.expert_ablation_sweep("hi", layer=1)
        self.assertEqual(len(r3["trials"]), 4)

    def test_agent_tools_schemas_and_dispatch(self) -> None:
        self.assertEqual(len(OPENAI_TOOLS), len(RAW_TOOLS))
        self.assertEqual(len(ANTHROPIC_TOOLS), len(RAW_TOOLS))
        out = dispatch_tool_call(
            self.client,
            "lab_extract_contrastive_direction",
            {
                "positive_prompts": ["verbose"],
                "negative_prompts": ["concise"],
                "layers": [0],
                "apply_scale": 0.75,
            },
        )
        self.assertEqual(out["n_layers"], 1)
        self.assertTrue(out["applied"]["ok"])
        self.assertAlmostEqual(self.state.directions["scale"], 0.75)

    def test_mcp_server_protocol(self) -> None:
        init = handle_jsonrpc_message(self.client, {"jsonrpc": "2.0", "id": 1, "method": "initialize"})
        self.assertEqual(init["result"]["serverInfo"]["name"], "mobiinfer-neuron-lab")

        listed = handle_jsonrpc_message(self.client, {"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
        tool_names = {t["name"] for t in listed["result"]["tools"]}
        self.assertIn("lab_compare", tool_names)
        self.assertIn("lab_reset", tool_names)

        called = handle_jsonrpc_message(
            self.client,
            {
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {"name": "lab_compare", "arguments": {"prompt": "Capital of France:"}},
            },
        )
        self.assertFalse(called["result"]["isError"])
        body = json.loads(called["result"]["content"][0]["text"])
        self.assertTrue(body["diff"]["distribution"]["top1_flipped"])


if __name__ == "__main__":
    unittest.main()
