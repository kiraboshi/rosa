#!/usr/bin/env python3
"""Zero-dependency MCP (Model Context Protocol) stdio server for MobiInfer Neuron Laboratory.

Allows any MCP-compatible online primary agent to safely inspect, probe, ablate, steer,
and hard-reset an on-device MobiInfer Android/desktop model over ADB forward or LAN.

Environment variables:
    MOBIINFER_LAB_URL   Base URL of MobiInfer Local API (default: http://127.0.0.1:8080)
    MOBIINFER_API_KEY   Optional Bearer API key if configured in MobiInfer Settings
"""

from __future__ import annotations

import json
import os
import sys
from typing import Any, Dict

from agent_tools import RAW_TOOLS, dispatch_tool_call
from client import NeuronLabClient


SERVER_INFO = {
    "name": "mobiinfer-neuron-lab",
    "version": "1.0.0",
}

PROTOCOL_VERSION = "2024-11-05"


def _mcp_tools() -> list[Dict[str, Any]]:
    return [
        {
            "name": t["name"],
            "description": t["description"],
            "inputSchema": t["parameters"],
        }
        for t in RAW_TOOLS
    ]


def handle_jsonrpc_message(client: NeuronLabClient, msg: Dict[str, Any]) -> Dict[str, Any] | None:
    method = msg.get("method")
    req_id = msg.get("id")
    params = msg.get("params") or {}

    # Notifications have no id and expect no response.
    if method == "notifications/initialized":
        return None

    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {"tools": {}},
                "serverInfo": SERVER_INFO,
            },
        }

    if method == "ping":
        return {"jsonrpc": "2.0", "id": req_id, "result": {}}

    if method == "tools/list":
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {"tools": _mcp_tools()},
        }

    if method == "tools/call":
        name = params.get("name", "")
        arguments = params.get("arguments") or {}
        try:
            data = dispatch_tool_call(client, name, arguments)
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "content": [{"type": "text", "text": json.dumps(data, indent=2)}],
                    "isError": False,
                },
            }
        except Exception as exc:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "content": [{"type": "text", "text": f"Error: {exc}"}],
                    "isError": True,
                },
            }

    if req_id is None:
        return None

    return {
        "jsonrpc": "2.0",
        "id": req_id,
        "error": {"code": -32601, "message": f"Method not found: {method}"},
    }


def main() -> int:
    base_url = os.environ.get("MOBIINFER_LAB_URL", "http://127.0.0.1:8080")
    api_key = os.environ.get("MOBIINFER_API_KEY") or None
    client = NeuronLabClient(base_url=base_url, api_key=api_key)

    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError as exc:
            resp = {
                "jsonrpc": "2.0",
                "id": None,
                "error": {"code": -32700, "message": f"Parse error: {exc}"},
            }
            sys.stdout.write(json.dumps(resp) + "\n")
            sys.stdout.flush()
            continue

        resp = handle_jsonrpc_message(client, msg)
        if resp is not None:
            sys.stdout.write(json.dumps(resp) + "\n")
            sys.stdout.flush()

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
