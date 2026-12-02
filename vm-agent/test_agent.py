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
                        "sudo rm -rf /", "sudo dd if=/dev/zero of=/dev/sda",
                        "git reset --hard", "git clean -fdx",
                        "git push origin main --force", "terraform destroy"):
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
                job = {"id": job_id, "status": "queued", "step": 0, "prompt": "19 adımı geçerek tamamla",
                       "cancel_requested": False, "reply": "", "plan": []}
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
                with patch.object(agent, "load_config", return_value={}), \
                     patch.object(agent, "cancelled", return_value=False), \
                     patch.object(agent, "nvidia_call", side_effect=responses), \
                     patch.object(agent, "execute_tool", return_value='{"exit_code": 0, "output": "ok"}'):
                    agent.run_agent(job)
                saved = agent.read_job(job_id)
                self.assertEqual(saved["status"], "completed")
                self.assertEqual(saved["step"], 20)
                self.assertIn("tamamlandı", saved["reply"])
            finally:
                agent.JOBS, agent.EVENTS = old_jobs, old_events



    def test_progress_is_persisted_and_visible(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            old_jobs, old_events = agent.JOBS, agent.EVENTS
            try:
                agent.JOBS = root / "jobs"
                agent.EVENTS = root / "events"
                created = agent.submit("VM sorunlarını incele")
                job = agent.read_job(created["id"])
                result = json.loads(agent.execute_tool(
                    "report_progress",
                    {"stage": "investigating", "message": "Servis logları inceleniyor",
                     "plan": ["Servis durumunu kontrol et", "Logları incele", "Düzeltmeyi doğrula"]},
                    created["id"], job
                ))
                self.assertTrue(result["ok"])
                saved = agent.read_job(created["id"])
                self.assertEqual(saved["phase"], "investigating")
                self.assertEqual(len(saved["plan"]), 3)
                self.assertEqual(agent.status(created["id"])["events"][-1]["type"], "progress")
            finally:
                agent.JOBS, agent.EVENTS = old_jobs, old_events

    def test_context_compaction_preserves_original_request_and_recent_tool_exchange(self):
        messages = [
            {"role": "system", "content": "SYSTEM"},
            {"role": "user", "content": "ORIGINAL REQUEST"}
        ]
        for index in range(20):
            messages.append({
                "role": "assistant",
                "tool_calls": [{
                    "id": f"call-{index}",
                    "function": {"name": "read_file", "arguments": "{}"}
                }]
            })
            messages.append({
                "role": "tool", "tool_call_id": f"call-{index}",
                "content": "evidence-" + ("x" * 5000)
            })
        compacted = agent.compact_messages(messages)
        self.assertEqual(compacted[0]["content"], "SYSTEM")
        self.assertEqual(compacted[1]["content"], "ORIGINAL REQUEST")
        self.assertTrue(compacted[2]["content"].startswith("Historical task context summary"))
        self.assertLess(len(compacted), len(messages))
        self.assertEqual(compacted[-1]["role"], "tool")
        self.assertEqual(compacted[-2]["role"], "assistant")

    def test_empty_model_reply_is_not_marked_completed(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            old_jobs, old_events = agent.JOBS, agent.EVENTS
            try:
                agent.JOBS = root / "jobs"
                agent.EVENTS = root / "events"
                job_id = "22345678-1234-5678-1234-567812345678"
                job = {"id": job_id, "status": "queued", "step": 0, "prompt": "Boş yanıtı test et",
                       "cancel_requested": False, "reply": "", "plan": []}
                with patch.object(agent, "load_config", return_value={}), \
                     patch.object(agent, "cancelled", return_value=False), \
                     patch.object(agent, "nvidia_call", return_value={"content": "", "tool_calls": []}):
                    agent.run_agent(job)
                saved = agent.read_job(job_id)
                self.assertEqual(saved["status"], "failed")
                self.assertIn("boş yanıt", saved["reply"])
            finally:
                agent.JOBS, agent.EVENTS = old_jobs, old_events

    def test_nvidia_retries_transient_rate_limit(self):
        import io
        error = __import__("urllib.error", fromlist=["HTTPError"]).HTTPError(
            "https://example.invalid", 429, "rate limited", None, io.BytesIO(b"rate limit")
        )
        class FakeResponse:
            def __enter__(self):
                return self
            def __exit__(self, exc_type, exc, tb):
                return False
            def read(self, size=-1):
                return json.dumps({"choices": [{"message": {"content": "ok"}}]}).encode("utf-8")
        with patch.object(agent, "urlopen", side_effect=[error, FakeResponse()]) as request, \
             patch.object(agent.time, "sleep"):
            message = agent.nvidia_call([], {"NVIDIA_API_KEY": "nvapi-test", "NVIDIA_MODEL": "test-model"})
        self.assertEqual(message["content"], "ok")
        self.assertEqual(request.call_count, 2)



    def test_repeated_read_tool_loop_is_interrupted(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            old_jobs, old_events = agent.JOBS, agent.EVENTS
            try:
                agent.JOBS = root / "jobs"
                agent.EVENTS = root / "events"
                job_id = "32345678-1234-5678-1234-567812345678"
                job = {"id": job_id, "status": "queued", "step": 0,
                       "prompt": "Aynı dosyayı tekrar tekrar okuma döngüsünü durdur",
                       "cancel_requested": False, "reply": "", "plan": []}
                responses = []
                for index in range(6):
                    responses.append({
                        "content": "",
                        "tool_calls": [{
                            "id": f"read-{index}",
                            "function": {"name": "read_file",
                                         "arguments": json.dumps({"path": "/tmp/probe.txt"})}
                        }]
                    })
                responses.append({"content": "Tekrarlanan okuma döngüsü engellendi.", "tool_calls": []})
                with patch.object(agent, "load_config", return_value={}), \
                     patch.object(agent, "cancelled", return_value=False), \
                     patch.object(agent, "nvidia_call", side_effect=responses), \
                     patch.object(agent, "execute_tool", return_value='{"content": "ok"}') as tool:
                    agent.run_agent(job)
                saved = agent.read_job(job_id)
                self.assertEqual(saved["status"], "completed")
                self.assertEqual(tool.call_count, 5)
                events = agent.status(job_id)["events"]
                self.assertTrue(any("tekrar sınırına" in item["message"] for item in events))
            finally:
                agent.JOBS, agent.EVENTS = old_jobs, old_events



if __name__ == "__main__":
    unittest.main()
