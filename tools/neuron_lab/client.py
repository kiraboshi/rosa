"""Zero-dependency Python client for the MobiInfer Neuron Laboratory HTTP API (/v1/lab/*).

Designed for both interactive research scripts and autonomous online agents experimenting
against an on-device Android (Hexagon HTP) or desktop (CPU/GPU) MobiInfer model.
"""

from __future__ import annotations

import contextlib
import json
import math
import urllib.error
import urllib.request
from typing import Any, Dict, Iterator, List, Optional, Sequence


class NeuronLabError(RuntimeError):
    """Raised when the Neuron Laboratory HTTP API returns an error or times out."""

    def __init__(self, message: str, status_code: Optional[int] = None, payload: Any = None):
        super().__init__(message)
        self.status_code = status_code
        self.payload = payload


class NeuronLabClient:
    """HTTP client for MobiInfer's /v1/lab/* endpoints with built-in reset safety."""

    def __init__(
        self,
        base_url: str = "http://127.0.0.1:8080",
        api_key: Optional[str] = None,
        timeout_s: float = 60.0,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.timeout_s = timeout_s

    def _request(
        self,
        method: str,
        path: str,
        body: Optional[Dict[str, Any]] = None,
        timeout_s: Optional[float] = None,
    ) -> Dict[str, Any]:
        url = f"{self.base_url}{path}"
        headers = {"Accept": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"

        data: Optional[bytes] = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body).encode("utf-8")

        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout_s or self.timeout_s) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw else {}
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode("utf-8", errors="replace")
            parsed: Any = raw
            try:
                parsed = json.loads(raw)
            except Exception:
                pass
            raise NeuronLabError(
                f"HTTP {exc.code} on {method} {path}: {parsed}",
                status_code=exc.code,
                payload=parsed,
            ) from exc
        except urllib.error.URLError as exc:
            raise NeuronLabError(f"Connection error on {method} {path}: {exc.reason}") from exc
        except TimeoutError as exc:
            raise NeuronLabError(f"Request timed out on {method} {path}") from exc

    # --- Core REST wrappers ---

    def info(self) -> Dict[str, Any]:
        return self._request("GET", "/v1/lab/info")

    def state(self) -> Dict[str, Any]:
        return self._request("GET", "/v1/lab/state")

    def set_interventions(
        self,
        *,
        neurons: Optional[List[Dict[str, Any]]] = None,
        heads: Optional[List[Dict[str, Any]]] = None,
        experts: Optional[List[Dict[str, Any]]] = None,
        mode: str = "replace",
    ) -> Dict[str, Any]:
        payload: Dict[str, Any] = {
            "mode": mode,
            "neurons": neurons or [],
            "heads": heads or [],
            "experts": experts or [],
        }
        return self._request("POST", "/v1/lab/interventions", payload)

    def set_directions(
        self,
        *,
        scale: float = 1.0,
        entries: Optional[List[Dict[str, Any]]] = None,
        path: Optional[str] = None,
        clear: bool = False,
    ) -> Dict[str, Any]:
        payload: Dict[str, Any] = {"scale": scale}
        if clear:
            payload["clear"] = True
        elif entries is not None:
            payload["entries"] = entries
        elif path is not None:
            payload["path"] = path
        return self._request("POST", "/v1/lab/directions", payload)

    def probe(
        self,
        prompt: Optional[str] = None,
        *,
        messages: Optional[List[Dict[str, str]]] = None,
        layers: Optional[List[int]] = None,
        capture_residual: bool = True,
        capture_attn_out: bool = False,
        capture_ffn_out: bool = False,
        capture_ffn_hidden: bool = False,
        capture_moe_router: bool = False,
        top_k_neurons: int = 16,
        return_raw_residual: bool = False,
        raw_dim_limit: int = 0,
        logit_lens_top_k: int = 0,
        logits_top_k: int = 10,
        interventions: Optional[Dict[str, Any]] = None,
        directions: Optional[Dict[str, Any]] = None,
        auto_restore: bool = True,
        timeout_ms: int = 30000,
    ) -> Dict[str, Any]:
        payload: Dict[str, Any] = {
            "capture_residual": capture_residual,
            "capture_attn_out": capture_attn_out,
            "capture_ffn_out": capture_ffn_out,
            "capture_ffn_hidden": capture_ffn_hidden,
            "capture_moe_router": capture_moe_router,
            "top_k_neurons": top_k_neurons,
            "return_raw_residual": return_raw_residual,
            "raw_dim_limit": raw_dim_limit,
            "logit_lens_top_k": logit_lens_top_k,
            "logits_top_k": logits_top_k,
            "auto_restore": auto_restore,
            "timeout_ms": timeout_ms,
        }
        if prompt is not None:
            payload["prompt"] = prompt
        if messages is not None:
            payload["messages"] = messages
        if layers is not None:
            payload["layers"] = layers
        if interventions is not None:
            payload["interventions"] = interventions
        if directions is not None:
            payload["directions"] = directions
        return self._request("POST", "/v1/lab/probe", payload, timeout_s=max(self.timeout_s, timeout_ms / 1000.0 + 10.0))

    def compare(
        self,
        prompt: Optional[str] = None,
        *,
        messages: Optional[List[Dict[str, str]]] = None,
        interventions: Optional[Dict[str, Any]] = None,
        directions: Optional[Dict[str, Any]] = None,
        max_tokens: int = 64,
        temperature: float = 0.0,
        seed: int = 42,
        probe: Optional[Dict[str, Any]] = None,
        baseline_mode: str = "clean",
        degeneracy_guard: bool = True,
        auto_restore: bool = True,
        timeout_ms: int = 60000,
    ) -> Dict[str, Any]:
        payload: Dict[str, Any] = {
            "max_tokens": max_tokens,
            "temperature": temperature,
            "seed": seed,
            "baseline_mode": baseline_mode,
            "degeneracy_guard": degeneracy_guard,
            "auto_restore": auto_restore,
            "timeout_ms": timeout_ms,
        }
        if prompt is not None:
            payload["prompt"] = prompt
        if messages is not None:
            payload["messages"] = messages
        if interventions is not None:
            payload["interventions"] = interventions
        if directions is not None:
            payload["directions"] = directions
        if probe is not None:
            payload["probe"] = probe
        return self._request("POST", "/v1/lab/compare", payload, timeout_s=max(self.timeout_s, timeout_ms / 1000.0 + 15.0))

    def sweep(
        self,
        prompt: Optional[str] = None,
        *,
        messages: Optional[List[Dict[str, str]]] = None,
        trials: List[Dict[str, Any]],
        max_tokens: int = 0,
        temperature: float = 0.0,
        seed: int = 42,
        target_text: Optional[str] = None,
        target_token_id: Optional[int] = None,
        timeout_ms: int = 120000,
    ) -> Dict[str, Any]:
        payload: Dict[str, Any] = {
            "trials": trials,
            "max_tokens": max_tokens,
            "temperature": temperature,
            "seed": seed,
            "timeout_ms": timeout_ms,
        }
        if prompt is not None:
            payload["prompt"] = prompt
        if messages is not None:
            payload["messages"] = messages
        if target_text is not None:
            payload["target_text"] = target_text
        if target_token_id is not None:
            payload["target_token_id"] = target_token_id
        return self._request("POST", "/v1/lab/sweep", payload, timeout_s=max(self.timeout_s, timeout_ms / 1000.0 + 15.0))

    def reset(self, *, unload_directions: bool = False, timeout_s: float = 15.0) -> Dict[str, Any]:
        return self._request(
            "POST",
            "/v1/lab/reset",
            {"unload_directions": unload_directions},
            timeout_s=timeout_s,
        )

    @contextlib.contextmanager
    def safe_session(self, *, unload_directions: bool = False) -> Iterator["NeuronLabClient"]:
        """Guarantees a hard reset of the on-device model when exiting the block or on error."""
        try:
            yield self
        finally:
            try:
                self.reset(unload_directions=unload_directions)
            except Exception:
                pass

    # --- High-level SOTA interpretability helpers ---

    def layer_ablation_sweep(
        self,
        prompt: str,
        layers: Sequence[int],
        *,
        site: str = "attn_out",
        op: str = "zero",
        value: float = 0.0,
        target_text: Optional[str] = None,
        max_tokens: int = 0,
    ) -> Dict[str, Any]:
        trials = [
            {
                "label": f"L{il}_{site}_{op}",
                "interventions": {
                    "neurons": [{"layer": il, "site": site, "op": op, "indices": [], "value": value}]
                },
            }
            for il in layers
        ]
        return self.sweep(prompt=prompt, trials=trials, target_text=target_text, max_tokens=max_tokens)

    def head_ablation_sweep(
        self,
        prompt: str,
        layer: int,
        heads: Optional[Sequence[int]] = None,
        *,
        scale: float = 0.0,
        target_text: Optional[str] = None,
    ) -> Dict[str, Any]:
        if heads is None:
            n_head = int(self.info()["model"]["n_head"])
            heads = range(n_head)
        trials = [
            {
                "label": f"L{layer}_H{h}",
                "interventions": {
                    "heads": [{"layer": layer, "heads": [int(h)], "op": "zero" if scale == 0.0 else "scale", "scale": scale}]
                },
            }
            for h in heads
        ]
        return self.sweep(prompt=prompt, trials=trials, target_text=target_text)

    def expert_ablation_sweep(
        self,
        prompt: str,
        layer: int,
        experts: Optional[Sequence[int]] = None,
        *,
        op: str = "disable",
        value: float = 0.0,
        target_text: Optional[str] = None,
    ) -> Dict[str, Any]:
        if experts is None:
            n_expert = int(self.info()["model"]["n_expert"])
            experts = range(n_expert)
        trials = [
            {
                "label": f"L{layer}_E{e}_{op}",
                "interventions": {
                    "experts": [{"layer": layer, "experts": [int(e)], "op": op, "value": value}]
                },
            }
            for e in experts
        ]
        return self.sweep(prompt=prompt, trials=trials, target_text=target_text)

    def extract_contrastive_direction(
        self,
        positive_prompts: Sequence[str],
        negative_prompts: Sequence[str],
        *,
        layers: Optional[Sequence[int]] = None,
        reference_orthogonal: bool = True,
        sublayer: str = "both",
        strength: float = 1.0,
    ) -> List[Dict[str, Any]]:
        """Extract live steering/ablation direction vectors directly on the on-device model.

        Captures raw residual stream vectors for positive vs. negative prompts via /v1/lab/probe
        and returns direction entries ready for set_directions() or compare(directions=...).
        When reference_orthogonal=True, orthogonalizes (mu_pos) against (mu_neg) so the
        negative reference state has zero projection (concise_orth construction).
        """
        if not positive_prompts or not negative_prompts:
            raise ValueError("Both positive_prompts and negative_prompts must be non-empty")

        layer_list = list(layers) if layers is not None else None

        def mean_residuals(prompts: Sequence[str]) -> Dict[int, List[float]]:
            accum: Dict[int, List[float]] = {}
            counts: Dict[int, int] = {}
            for p in prompts:
                res = self.probe(
                    prompt=p,
                    layers=layer_list,
                    capture_residual=True,
                    return_raw_residual=True,
                    top_k_neurons=0,
                    interventions={},
                    directions={},
                )
                for act in res.get("activations", []):
                    if act.get("site") != "residual_post_ffn" or "raw" not in act:
                        continue
                    il = int(act["layer"])
                    raw = act["raw"]
                    if il not in accum:
                        accum[il] = [float(x) for x in raw]
                        counts[il] = 1
                    else:
                        acc = accum[il]
                        for i, x in enumerate(raw):
                            acc[i] += float(x)
                        counts[il] += 1
            return {
                il: [v / counts[il] for v in vec]
                for il, vec in accum.items()
                if counts[il] > 0
            }

        mu_pos = mean_residuals(positive_prompts)
        mu_neg = mean_residuals(negative_prompts)

        entries: List[Dict[str, Any]] = []
        for il in sorted(set(mu_pos.keys()) & set(mu_neg.keys())):
            vp = mu_pos[il]
            vn = mu_neg[il]
            if reference_orthogonal:
                neg_norm_sq = sum(x * x for x in vn)
                if neg_norm_sq > 1e-12:
                    dot = sum(a * b for a, b in zip(vp, vn))
                    proj = dot / neg_norm_sq
                    diff = [a - proj * b for a, b in zip(vp, vn)]
                else:
                    diff = [a - b for a, b in zip(vp, vn)]
            else:
                diff = [a - b for a, b in zip(vp, vn)]

            norm = math.sqrt(sum(x * x for x in diff))
            if norm <= 1e-8:
                continue
            unit = [x / norm for x in diff]
            entries.append(
                {
                    "layer": il,
                    "sublayer": sublayer,
                    "strength": strength,
                    "orthonormalize": True,
                    "vectors": [unit],
                }
            )
        return entries
