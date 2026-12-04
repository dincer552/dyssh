import base64
import importlib.util
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

MODULE_PATH = Path(__file__).with_name("zeroclaw_bridge.py")
SPEC = importlib.util.spec_from_file_location("dyssh_zeroclaw_bridge", MODULE_PATH)
bridge = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = bridge
SPEC.loader.exec_module(bridge)


class ZeroClawBridgeTests(unittest.TestCase):
    def test_sends_authenticated_a2a_message_and_extracts_reply(self):
        with tempfile.TemporaryDirectory() as temp:
            token_path = Path(temp) / "token.json"
            token_path.write_text(json.dumps({"token": "vm-only-token"}), encoding="utf-8")
            response_body = json.dumps({
                "jsonrpc": "2.0",
                "id": "request-id",
                "result": {
                    "task": {
                        "status": {"state": "COMPLETED"},
                        "artifacts": [{"parts": [{"text": "VM yanıtı"}]}],
                    }
                },
            }).encode()
            with patch.object(bridge, "TOKEN_PATH", token_path), \
                 patch.object(bridge, "_request_json", return_value=json.loads(response_body)) as request:
                result = bridge.ask("Servis durumunu özetle")

            self.assertEqual(result, {"ok": True, "response": "VM yanıtı"})
            args, kwargs = request.call_args
            self.assertEqual(args[0], "/a2a/ops")
            self.assertEqual(kwargs["headers"]["Authorization"], "Bearer vm-only-token")
            self.assertEqual(kwargs["headers"]["A2A-Version"], "1.0")
            self.assertEqual(kwargs["payload"]["params"]["message"]["role"], "ROLE_USER")
            self.assertEqual(kwargs["payload"]["params"]["message"]["parts"][0]["text"], "Servis durumunu özetle")
            self.assertEqual(json.loads(token_path.read_text(encoding="utf-8"))["history"], [{"role": "user", "text": "Servis durumunu özetle"}, {"role": "assistant", "text": "VM yanıtı"}])
            self.assertNotIn("contextId", kwargs["payload"]["params"]["message"])

    def test_pairs_once_and_stores_token_with_private_permissions(self):
        with tempfile.TemporaryDirectory() as temp:
            token_path = Path(temp) / "private" / "token.json"
            code_result = type("Completed", (), {"stdout": '{"pairing_code":"one-time-code"}'})()
            with patch.object(bridge, "TOKEN_PATH", token_path), \
                 patch.object(bridge, "ZEROCLAW_BINARY", Path(temp) / "zeroclaw"), \
                 patch.object(bridge.subprocess, "run", return_value=code_result), \
                 patch.object(
                     bridge,
                     "_request_json",
                     return_value={"paired": True, "persisted": True, "token": "vm-only-token"},
                 ) as request:
                bridge.ZEROCLAW_BINARY.touch()
                token = bridge._pair_gateway()

            self.assertEqual(token, "vm-only-token")
            self.assertEqual(json.loads(token_path.read_text(encoding="utf-8")), {"token": "vm-only-token"})
            self.assertEqual(request.call_args.args[0], "/pair")
            self.assertEqual(request.call_args.kwargs["payload"], {})
            self.assertEqual(request.call_args.kwargs["headers"], {"X-Pairing-Code": "one-time-code"})
            if os.name == "posix":
                self.assertEqual(token_path.stat().st_mode & 0o777, 0o600)
                self.assertEqual(token_path.parent.stat().st_mode & 0o777, 0o700)

    def test_rejects_a2a_errors_and_missing_responses(self):
        with self.assertRaises(bridge.BridgeError):
            bridge._response_text({"error": {"message": "agent unavailable"}})
        with self.assertRaises(bridge.BridgeError):
            bridge._response_text({"result": {"task": {"status": {"state": "COMPLETED"}, "artifacts": []}}})

    def test_rejects_oversized_prompt_before_pairing(self):
        with patch.object(bridge, "_pair_gateway") as pair:
            with self.assertRaisesRegex(bridge.BridgeError, "16 KB"):
                bridge.ask("x" * (bridge.MAX_PROMPT_BYTES + 1))
        pair.assert_not_called()

    def test_command_line_emits_json_without_echoing_invalid_input(self):
        output = io.StringIO()
        with patch.object(sys, "argv", ["zeroclaw_bridge.py", "--prompt-b64", base64.b64encode(b"\xff").decode()]), \
             patch("sys.stdout", output):
            exit_code = bridge.main()
        self.assertEqual(exit_code, 0)
        self.assertEqual(json.loads(output.getvalue()), {"ok": False, "error": "The message encoding is invalid."})


if __name__ == "__main__":
    unittest.main()
