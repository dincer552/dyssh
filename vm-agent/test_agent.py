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
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.old_database = agent.persistence.DATABASE
        self.old_initialized = agent.persistence._INITIALIZED_DATABASE
        self.old_jobs, self.old_events = agent.JOBS, agent.EVENTS
        agent.persistence.DATABASE = self.root / "state.sqlite3"
        agent.persistence._INITIALIZED_DATABASE = None
        agent.JOBS = self.root / "jobs"
        agent.EVENTS = self.root / "events"

    def tearDown(self):
        agent.persistence.DATABASE = self.old_database
        agent.persistence._INITIALIZED_DATABASE = None
        agent.JOBS, agent.EVENTS = self.old_jobs, self.old_events
        self.temp.cleanup()

    def test_redacts_nvidia_key(self):
        text = "NVIDIA_API_KEY=nvapi-abcdefghijklmnopqrstuvwx"
        self.assertNotIn("nvapi-", agent.redact(text))
        self.assertIn("[REDACTED]", agent.redact(text))
        aws = 'AWS_SECRET_ACCESS_KEY="super-secret-value"'
        self.assertNotIn("super-secret-value", agent.redact(aws))

    def test_github_tool_receives_only_app_config_and_redacts_output(self):
        config = {
            "NVIDIA_API_KEY": "nvapi-abcdefghijklmnopqrstuvwx",
            "GITHUB_APP_ID": "6019198",
            "GITHUB_APP_INSTALLATION_ID": "188108575",
            "GITHUB_APP_OWNER": "dincer552",
        }
        with patch.object(agent, "load_config", return_value=config), patch.object(
            agent.github_app,
            "list_repositories",
            return_value={"note": "NVIDIA_API_KEY=nvapi-abcdefghijklmnopqrstuvwx"},
        ) as list_repositories:
            result = agent.execute_tool("github_list_repositories", {}, "12345678-1234-1234-1234-123456789abc")

        list_repositories.assert_called_once_with({
            "GITHUB_APP_ID": "6019198",
            "GITHUB_APP_INSTALLATION_ID": "188108575",
            "GITHUB_APP_OWNER": "dincer552",
        })
        self.assertNotIn("nvapi-", result)
        self.assertIn("[REDACTED]", result)

    def test_github_tool_outputs_are_valid_json_within_model_limit(self):
        long_logs = "\n".join(["diagnostic line"] * 4000)
        with patch.object(agent, "load_config", return_value={}), patch.object(
            agent.github_app,
            "action_logs",
            return_value={"job_id": 123, "logs": long_logs},
        ):
            result = agent.execute_tool(
                "github_action_logs",
                {"owner": "dincer552", "repository": "dyssh", "job_id": 123},
                "12345678-1234-1234-1234-123456789abc",
            )

        payload = json.loads(result)
        self.assertTrue(payload["truncated"])
        self.assertLessEqual(len(result), agent.MAX_TOOL_OUTPUT_TO_MODEL)

    def test_blocks_sensitive_path(self):
        with self.assertRaises(PermissionError):
            agent.safe_path("/home/azureuser/.ssh/id_ed25519")
        with self.assertRaises(PermissionError):
            agent.safe_path("/etc/dyssh-ai/agent.env")
        with self.assertRaises(PermissionError):
            agent.safe_path("/etc/dyssh-ai/github-app.pem")
        with self.assertRaises(PermissionError):
            agent.check_command("cat /etc/dyssh-ai/github-app.pem")

    def test_blocks_destructive_commands(self):
        for command in ("sudo mkfs.ext4 /dev/sda", "sudo wipefs -a /dev/sda",
                        "sudo rm -rf /", "sudo dd if=/dev/zero of=/dev/sda",
                        "git reset --hard", "git clean -fdx",
                        "git push origin main", "git push origin main --force",
                        "git credential fill", "terraform destroy"):
            with self.subTest(command=command):
                with self.assertRaises(PermissionError):
                    agent.check_command(command)

    def test_allows_normal_admin_commands(self):
        agent.check_command("sudo systemctl status nginx")
        agent.check_command("df -h && free -h")

    def test_scheduler_runs_fifo_tasks_bounded_by_distinct_conversations(self):
        pending = [
            {"id": "a1", "conversation_id": "chat-a"},
            {"id": "a2", "conversation_id": "chat-a"},
            {"id": "b1", "conversation_id": "chat-b"},
            {"id": "c1", "conversation_id": "chat-c"},
        ]
        selected = agent.select_runnable_tasks(pending, set(), 2)
        self.assertEqual([item["id"] for item in selected], ["a1", "b1"])

        next_selected = agent.select_runnable_tasks(pending[1:], {"chat-a", "chat-b"}, 2)
        self.assertEqual([item["id"] for item in next_selected], ["c1"])

    def test_shell_commands_are_serialized_with_a_bounded_wait(self):
        agent.LOCAL_MUTATION_LOCK.acquire()
        try:
            with patch.object(agent, "COMMAND_QUEUE_TIMEOUT", 0.01), \
                 patch.object(agent, "cancelled", return_value=False):
                with self.assertRaisesRegex(TimeoutError, "Başka bir VM değişikliği çalışıyor"):
                    agent.execute_tool("run_command", {"command": "echo test"}, "task-1")
        finally:
            agent.LOCAL_MUTATION_LOCK.release()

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
        created = agent.submit("19 adımı geçerek tamamla")
        job = agent.read_job(created["id"])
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
        saved = agent.read_job(created["id"])
        self.assertEqual(saved["status"], "completed")
        self.assertEqual(saved["step"], 20)
        self.assertIn("tamamlandı", saved["reply"])

    def test_interrupted_tool_is_not_replayed_after_checkpoint_recovery(self):
        created = agent.submit("Yarım kalmış komut durumunu güvenle kurtar")
        job = agent.read_job(created["id"])
        call = {
            "id": "uncertain-call",
            "type": "function",
            "function": {
                "name": "run_command",
                "arguments": json.dumps({"command": "touch /tmp/uncertain-state"}),
            },
        }
        job["status"] = "running"
        job["messages"] = [
            {"role": "system", "content": "SYSTEM"},
            {"role": "user", "content": job["prompt"]},
            {"role": "assistant", "content": "", "tool_calls": [call]},
        ]
        job["inflight_tool_call_id"] = call["id"]
        job["tool_cursor"] = 0
        agent.update_job(job, checkpoint=True, reason="tool_started")
        agent.persistence.recover_interrupted_tasks()

        with patch.object(agent, "load_config", return_value={}), \
             patch.object(agent, "cancelled", return_value=False), \
             patch.object(agent, "nvidia_call", return_value={
                 "content": "Önceki komutun durumu güvenle incelendi.",
                 "tool_calls": [],
             }), \
             patch.object(agent, "execute_tool") as execute:
            agent.run_agent(agent.read_job(created["id"]))

        saved = agent.read_job(created["id"])
        self.assertEqual(saved["status"], "completed")
        execute.assert_not_called()
        self.assertTrue(any(
            "yeniden çalıştırılmadı" in item["message"]
            for item in agent.status(created["id"])["events"]
        ))

    def test_chat_memory_is_summarized_with_nim_and_stays_within_its_chat(self):
        chat = agent.persistence.create_conversation("Uzun bağlam")
        for index in range(10):
            agent.persistence.add_message(chat["id"], "user", f"İstek {index}")
            agent.persistence.add_message(chat["id"], "assistant", f"Yanıt {index}")
        other_chat = agent.persistence.create_conversation("Başka sohbet")
        agent.persistence.add_message(other_chat["id"], "user", "Başka bağlam")
        task = agent.submit("Sohbet içinde devam et", conversation_id=chat["id"])
        responses = [
            {"content": "Önceki işler özetlendi.", "tool_calls": []},
            {"content": "Görev tamamlandı.", "tool_calls": []},
        ]

        with patch.object(agent, "load_config", return_value={}), \
             patch.object(agent, "cancelled", return_value=False), \
             patch.object(agent, "nvidia_call", side_effect=responses) as model:
            agent.run_agent(agent.read_job(task["id"]))

        self.assertEqual(model.call_count, 2)
        self.assertFalse(model.call_args_list[0].kwargs["with_tools"])
        self.assertIn("Önceki işler özetlendi.", agent.persistence.get_conversation(chat["id"])["memory_summary"])
        self.assertEqual(agent.persistence.get_conversation(other_chat["id"])["memory_summary"], "")

    def test_chat_task_api_supports_crud_status_checkpoints_and_pagination(self):
        created = agent._api({"action": "chat.create", "title": "API sohbeti"})
        chat_id = created["chat"]["id"]
        second = agent._api({"action": "chat.create", "title": "Diğer sohbet"})["chat"]["id"]
        for index in range(7):
            agent.persistence.add_message(chat_id, "user", f"Mesaj {index}")

        page = agent._api({"action": "chat.messages", "chat_id": chat_id, "limit": 3})
        older = agent._api({
            "action": "chat.messages",
            "chat_id": chat_id,
            "before": page["before"],
            "limit": 3,
        })
        task = agent._api({
            "action": "task.submit",
            "chat_id": chat_id,
            "prompt": "Kontrol görevi",
        })["task"]
        state = agent._api({"action": "chat.get", "chat_id": chat_id})
        cancelled = agent._api({"action": "task.cancel", "task_id": task["id"]})
        checkpoints = agent._api({"action": "task.checkpoints", "task_id": task["id"]})

        self.assertEqual([item["content"] for item in page["messages"]], ["Mesaj 4", "Mesaj 5", "Mesaj 6"])
        self.assertTrue(page["has_more"])
        self.assertEqual([item["content"] for item in older["messages"]], ["Mesaj 1", "Mesaj 2", "Mesaj 3"])
        self.assertEqual(state["chat"]["id"], chat_id)
        self.assertEqual(len(state["tasks"]), 1)
        self.assertEqual(cancelled["status"], "cancellation_requested")
        self.assertTrue(checkpoints["checkpoints"])
        self.assertNotEqual(chat_id, second)
        self.assertTrue(agent._api({"action": "chat.delete", "chat_id": second})["deleted"])
        self.assertTrue(agent._api({"action": "task.delete", "task_id": task["id"]})["deleted"])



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
        created = agent.submit("Boş yanıtı test et")
        job = agent.read_job(created["id"])
        with patch.object(agent, "load_config", return_value={}), \
             patch.object(agent, "cancelled", return_value=False), \
             patch.object(agent, "nvidia_call", return_value={"content": "", "tool_calls": []}):
            agent.run_agent(job)
        saved = agent.read_job(created["id"])
        self.assertEqual(saved["status"], "failed")
        self.assertIn("boş yanıt", saved["reply"])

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
        created = agent.submit("Aynı dosyayı tekrar tekrar okuma döngüsünü durdur")
        job = agent.read_job(created["id"])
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
        saved = agent.read_job(created["id"])
        self.assertEqual(saved["status"], "completed")
        self.assertEqual(tool.call_count, 5)
        events = agent.status(created["id"])["events"]
        self.assertTrue(any("tekrar sınırına" in item["message"] for item in events))

    def test_repeated_github_commit_tool_is_limited(self):
        created = agent.submit("Aynı GitHub commit çağrısını tekrarlama")
        job = agent.read_job(created["id"])
        args = {
            "owner": "dincer552",
            "repository": "dyssh",
            "message": "Update file",
            "files": [{"path": "src/Feature.kt", "content": "class Feature"}],
        }
        responses = [
            {
                "content": "",
                "tool_calls": [{
                    "id": f"commit-{index}",
                    "function": {
                        "name": "github_commit_files",
                        "arguments": json.dumps(args),
                    },
                }],
            }
            for index in range(4)
        ]
        responses.append({"content": "Tekrarlanan commit engellendi.", "tool_calls": []})
        with patch.object(agent, "load_config", return_value={}), \
             patch.object(agent, "cancelled", return_value=False), \
             patch.object(agent, "nvidia_call", side_effect=responses), \
             patch.object(agent, "execute_tool", return_value='{"commit": "ok"}') as tool:
            agent.run_agent(job)

        self.assertEqual(agent.read_job(created["id"])["status"], "completed")
        self.assertEqual(tool.call_count, agent.MAX_IDENTICAL_MUTATIONS)
        events = agent.status(created["id"])["events"]
        self.assertTrue(any("tekrar sınırına" in item["message"] for item in events))



if __name__ == "__main__":
    unittest.main()
