import importlib.util
import json
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path

MODULE_PATH = Path(__file__).with_name("agent.py")
SPEC = importlib.util.spec_from_file_location("dyssh_vm_agent", MODULE_PATH)
agent = importlib.util.module_from_spec(SPEC)
import sys
sys.modules[SPEC.name] = agent
SPEC.loader.exec_module(agent)


class AgentSafetyTests(unittest.TestCase):
    def test_redacts_nvidia_key(self):
        text = "NVIDIA_API_KEY=nvapi-abcdefghijklmnopqrstuvwx"
        self.assertNotIn("nvapi-", agent.redact(text))
        self.assertIn("[REDACTED]", agent.redact(text))

    def test_blocks_sensitive_path(self):
        with self.assertRaises(PermissionError):
            agent.safe_path("/home/azureuser/.ssh/id_ed25519")
        with self.assertRaises(PermissionError):
            agent.safe_path("/etc/dyssh-ai/agent.env")

    def test_blocks_destructive_commands(self):
        for command in ("sudo mkfs.ext4 /dev/sda", "sudo wipefs -a /dev/sda",
                        "sudo rm -rf /", "sudo dd if=/dev/zero of=/dev/sda"):
            with self.subTest(command=command):
                with self.assertRaises(PermissionError):
                    agent.check_command(command)

    def test_allows_normal_admin_commands(self):
        agent.check_command("sudo systemctl status nginx")
        agent.check_command("df -h && free -h")

    def test_persistent_job_queue_and_events(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            old_jobs, old_events = agent.JOBS, agent.EVENTS
            try:
                agent.JOBS = root / "jobs"
                agent.EVENTS = root / "events"
                result = agent.submit("VM CPU ve RAM durumunu incele")
                job = agent.read_job(result["id"])
                self.assertEqual(job["status"], "queued")
                agent.event(result["id"], "Test olayı", "status")
                snapshot = agent.status(result["id"])
                self.assertEqual(snapshot["job"]["id"], result["id"])
                self.assertEqual(snapshot["events"][0]["message"], "Görev kuyruğa alındı.")
                self.assertEqual(snapshot["events"][1]["message"], "Test olayı")
            finally:
                agent.JOBS, agent.EVENTS = old_jobs, old_events


    def test_agent_continues_past_18_steps_until_model_finishes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            old_jobs, old_events = agent.JOBS, agent.EVENTS
            try:
                agent.JOBS = root / "jobs"
                agent.EVENTS = root / "events"
                job_id = "12345678-1234-5678-1234-567812345678"
                job = {"id": job_id, "status": "queued", "step": 0,
                       "cancel_requested": False, "reply": ""}
                responses = []
                for index in range(19):
                    responses.append({
                        "content": "",
                        "tool_calls": [{
                            "id": f"call-{index}",
                            "function": {"name": "run_command",
                                         "arguments": json.dumps({"command": f"echo {index}"})}
                        }]
                    })
                responses.append({"content": "Görev 19 adımdan sonra tamamlandı.", "tool_calls": []})
                with patch.object(agent, "load_config", return_value={}), \\
                     patch.object(agent, "cancelled", return_value=False), \\
                     patch.object(agent, "nvidia_call", side_effect=responses), \\
                     patch.object(agent, "execute_tool", return_value='{"exit_code": 0, "output": "ok"}'):
                    agent.run_agent(job)
                saved = agent.read_job(job_id)
                self.assertEqual(saved["status"], "completed")
                self.assertEqual(saved["step"], 20)
                self.assertIn("tamamlandı", saved["reply"])
            finally:
                agent.JOBS, agent.EVENTS = old_jobs, old_events



if __name__ == "__main__":
    unittest.main()
