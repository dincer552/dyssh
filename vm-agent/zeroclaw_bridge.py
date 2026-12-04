#!/usr/bin/env python3
"""Private SSH-side bridge from DYSSH to the ZeroClaw localhost A2A API."""

from __future__ import annotations

import argparse
import base64
import json
import os
import subprocess
import sys
import urllib.error
import urllib.request
import uuid
from pathlib import Path

GATEWAY_URL = "http://127.0.0.1:42617"
AGENT_ALIAS = "ops"
MAX_PROMPT_BYTES = 8192
REQUEST_TIMEOUT_SECONDS = 270
HOME = Path.home()
ZEROCLAW_BINARY = HOME / ".cargo" / "bin" / "zeroclaw"
TOKEN_PATH = HOME / ".zeroclaw" / "dyssh-android" / "gateway-token.json"


class BridgeError(Exception):
    pass


def _request_json(
    path: str,
    *,
    payload: dict | None = None,
    headers: dict[str, str] | None = None,
    timeout: int = 15,
) -> dict:
    request_headers = {"Accept": "application/json"}
    request_headers.update(headers or {})
    data = None
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        request_headers["Content-Type"] = "application/json"
    request = urllib.request.Request(
        GATEWAY_URL + path,
        data=data,
        headers=request_headers,
        method="POST" if data is not None else "GET",
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            body = response.read(65_537)
    except urllib.error.HTTPError as error:
        if path == "/pair" and error.code in (400, 403):
            raise BridgeError("ZeroClaw pairing failed; check the gateway pairing code.") from None
        if error.code == 401:
            raise BridgeError("ZeroClaw gateway rejected its VM-local pairing token.") from None
        if error.code == 404 and path.startswith("/a2a/"):
            raise BridgeError(
                "ZeroClaw A2A is disabled or ops is unpublished; enable a2a.server "
                "and agents.ops.a2a.published on the VM."
            ) from None
        raise BridgeError(f"ZeroClaw gateway returned HTTP {error.code}.") from None
    except (TimeoutError, urllib.error.URLError, OSError) as error:
        reason = getattr(error, "reason", None)
        if isinstance(reason, TimeoutError) or isinstance(error, TimeoutError):
            raise BridgeError("ZeroClaw gateway request timed out.") from None
        raise BridgeError("Cannot reach the ZeroClaw gateway at 127.0.0.1:42617.") from None

    if len(body) > 65_536:
        raise BridgeError("ZeroClaw gateway response exceeded the size limit.")
    try:
        parsed = json.loads(body)
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise BridgeError("ZeroClaw gateway returned invalid JSON.") from None
    if not isinstance(parsed, dict):
        raise BridgeError("ZeroClaw gateway returned an unexpected response.")
    return parsed


def _save_token(token: str) -> None:
    try:
        TOKEN_PATH.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        os.chmod(TOKEN_PATH.parent, 0o700)
        temporary_path = TOKEN_PATH.with_suffix(".tmp")
        descriptor = os.open(temporary_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(descriptor, "w", encoding="utf-8") as token_file:
            json.dump({"token": token}, token_file)
            token_file.write("\n")
        os.replace(temporary_path, TOKEN_PATH)
        os.chmod(TOKEN_PATH, 0o600)
    except OSError:
        raise BridgeError("Could not save the ZeroClaw pairing token securely on the VM.") from None


def _load_token() -> str | None:
    try:
        raw = TOKEN_PATH.read_text(encoding="utf-8")
    except FileNotFoundError:
        return None
    except OSError:
        raise BridgeError("Cannot read the private ZeroClaw pairing token on the VM.") from None
    try:
        token = json.loads(raw).get("token")
    except (json.JSONDecodeError, AttributeError):
        raise BridgeError("The VM-local ZeroClaw pairing token is invalid; remove it and pair again.") from None
    if not isinstance(token, str) or not token:
        raise BridgeError("The VM-local ZeroClaw pairing token is invalid; remove it and pair again.")
    return token


def _load_context_id() -> str | None:
    try:
        state = json.loads(TOKEN_PATH.read_text(encoding="utf-8"))
    except (FileNotFoundError, OSError, json.JSONDecodeError):
        return None
    context_id = state.get("context_id") if isinstance(state, dict) else None
    return context_id if isinstance(context_id, str) and context_id else None


def _save_context_id(context_id: str) -> None:
    try:
        state = json.loads(TOKEN_PATH.read_text(encoding="utf-8"))
        if not isinstance(state, dict):
            state = {}
        state["context_id"] = context_id
        temporary_path = TOKEN_PATH.with_suffix(".tmp")
        descriptor = os.open(temporary_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(descriptor, "w", encoding="utf-8") as state_file:
            json.dump(state, state_file)
            state_file.write("\\n")
        os.replace(temporary_path, TOKEN_PATH)
        os.chmod(TOKEN_PATH, 0o600)
    except (OSError, json.JSONDecodeError):
        raise BridgeError("Could not save the ZeroClaw conversation context securely on the VM.") from None


def _pair_gateway() -> str:
    if not ZEROCLAW_BINARY.is_file():
        raise BridgeError("ZeroClaw was not found at ~/.cargo/bin/zeroclaw.")
    try:
        completed = subprocess.run(
            [str(ZEROCLAW_BINARY), "gateway", "get-paircode", "--json"],
            check=True,
            capture_output=True,
            text=True,
            timeout=20,
        )
    except (OSError, subprocess.SubprocessError):
        raise BridgeError("Could not obtain a ZeroClaw pairing code on the VM.") from None
    try:
        pairing_code = json.loads(completed.stdout).get("pairing_code")
    except (json.JSONDecodeError, AttributeError):
        raise BridgeError("ZeroClaw did not return a valid pairing code.") from None
    if not isinstance(pairing_code, str) or not pairing_code:
        raise BridgeError("ZeroClaw did not return a pairing code.")

    paired = _request_json(
        "/pair",
        payload={},
        headers={"X-Pairing-Code": pairing_code},
    )
    token = paired.get("token")
    if paired.get("paired") is not True or paired.get("persisted") is not True:
        raise BridgeError("ZeroClaw pairing did not persist; no token was saved.")
    if not isinstance(token, str) or not token:
        raise BridgeError("ZeroClaw pairing did not return a usable token.")
    _save_token(token)
    return token


def _response_text(response: dict) -> str:
    error = response.get("error")
    if isinstance(error, dict):
        message = error.get("message")
        raise BridgeError(f"ZeroClaw A2A error: {message}" if isinstance(message, str) else "ZeroClaw A2A request failed.")
    result = response.get("result")
    if not isinstance(result, dict):
        raise BridgeError("ZeroClaw ops returned no result.")

    message = result.get("message")
    if isinstance(message, dict):
        parts = message.get("parts", [])
        texts = [part["text"] for part in parts if isinstance(part, dict) and isinstance(part.get("text"), str)]
        if texts:
            return "\n".join(texts).strip()

    task = result.get("task")
    if not isinstance(task, dict):
        raise BridgeError("ZeroClaw ops returned no task or message.")
    status = task.get("status")
    if isinstance(status, dict):
        state = status.get("state")
        if isinstance(state, str) and state.upper() in {"FAILED", "CANCELED", "REJECTED"}:
            raise BridgeError("ZeroClaw ops did not complete the request.")

    artifacts = task.get("artifacts", [])
    texts = [
        part["text"]
        for artifact in artifacts
        if isinstance(artifact, dict)
        for part in artifact.get("parts", [])
        if isinstance(part, dict) and isinstance(part.get("text"), str)
    ]
    if not texts:
        raise BridgeError("ZeroClaw ops completed without a text response.")
    return "\n".join(texts).strip()


def ask(prompt: str) -> dict:
    if not prompt.strip():
        raise BridgeError("The message cannot be empty.")
    if len(prompt.encode("utf-8")) > MAX_PROMPT_BYTES:
        raise BridgeError("The message is too long; the limit is 8 KB.")

    token = _load_token()
    if token is None:
        token = _pair_gateway()

    request_id = str(uuid.uuid4())
    context_id = _load_context_id()
    message = {
        "messageId": str(uuid.uuid4()),
        "role": "ROLE_USER",
        "parts": [{"text": prompt}],
    }
    if context_id:
        message["contextId"] = context_id
    payload = {
        "jsonrpc": "2.0",
        "id": request_id,
        "method": "SendMessage",
        "params": {"message": message},
    }
    response = _request_json(
        f"/a2a/{AGENT_ALIAS}",
        payload=payload,
        headers={
            "Authorization": f"Bearer {token}",
            "A2A-Version": "1.0",
        },
        timeout=REQUEST_TIMEOUT_SECONDS,
    )
    result = response.get("result", {})
    task = result.get("task") if isinstance(result, dict) else None
    returned_context = task.get("contextId") if isinstance(task, dict) else None
    if isinstance(returned_context, str) and returned_context:
        _save_context_id(returned_context)
    answer = _response_text(response)
    if not answer:
        raise BridgeError("ZeroClaw ops returned an empty response.")
    return {"ok": True, "response": answer}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--prompt-b64", required=True)
    args = parser.parse_args()
    try:
        raw_prompt = base64.b64decode(args.prompt_b64, validate=True)
        prompt = raw_prompt.decode("utf-8")
        result = ask(prompt)
    except (ValueError, UnicodeDecodeError):
        result = {"ok": False, "error": "The message encoding is invalid."}
    except BridgeError as error:
        result = {"ok": False, "error": str(error)}
    print(json.dumps(result, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
