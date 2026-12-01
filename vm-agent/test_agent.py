import importlib.util
import json
import tempfile
import unittest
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


if __name__ == "__main__":
    unittest.main()
