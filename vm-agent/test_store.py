import tempfile
import unittest
from pathlib import Path

import store


class ConversationStoreTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.previous_database = store.DATABASE
        store.DATABASE = Path(self.temp.name) / "state.sqlite3"
        store._INITIALIZED_DATABASE = None
        store.initialize()

    def tearDown(self):
        store.DATABASE = self.previous_database
        store._INITIALIZED_DATABASE = None
        self.temp.cleanup()

    def test_chats_isolate_messages_tasks_and_memory(self):
        first = store.create_conversation("Birinci sohbet")
        second = store.create_conversation("İkinci sohbet")
        first_task = store.create_task(first["id"], "İlk görev")
        second_task = store.create_task(second["id"], "Diğer görev")

        store.add_message(first["id"], "assistant", "İlk yanıt", first_task["id"])
        store.save_conversation_summary(first["id"], "yalnız ilk sohbet", None)

        first_state = store.get_conversation(first["id"])
        second_state = store.get_conversation(second["id"])
        self.assertEqual(first_state["memory_summary"], "yalnız ilk sohbet")
        self.assertEqual(second_state["memory_summary"], "")
        self.assertEqual(len(store.list_messages(first["id"])), 2)
        self.assertEqual(len(store.list_messages(second["id"])), 1)
        self.assertEqual(len(store.list_tasks(first["id"])), 1)
        self.assertEqual(len(store.list_tasks(second["id"])), 1)
        self.assertNotEqual(first_task["id"], first["id"])
        self.assertNotEqual(second_task["id"], second["id"])

    def test_chat_list_reports_latest_task_status_with_all_statuses(self):
        chat = store.create_conversation("Durum etiketleri")
        first = store.create_task(chat["id"], "Tamamlanan görev")
        first["status"] = "completed"
        store.update_task(first)

        failed = store.create_task(chat["id"], "Başarısız görev")
        failed["status"] = "failed"
        store.update_task(failed)

        listed = next(item for item in store.list_conversations() if item["id"] == chat["id"])
        self.assertEqual(listed["latest_task_status"], "failed")
        self.assertEqual(listed["task_count"], 2)
        self.assertEqual(listed["active_task_count"], 0)

        failed["status"] = "running"
        store.update_task(failed)
        listed = next(item for item in store.list_conversations() if item["id"] == chat["id"])
        self.assertEqual(listed["latest_task_status"], "running")
        self.assertEqual(listed["active_task_count"], 1)

    def test_task_checkpoint_and_events_survive_reopening_database(self):
        chat = store.create_conversation()
        task = store.create_task(chat["id"], "Uzun görev")
        task["status"] = "running"
        task["step"] = 7
        task["messages"] = [
            {"role": "system", "content": "system"},
            {"role": "user", "content": "Uzun görev"},
        ]
        checkpoint_id = store.update_task(task, checkpoint=True, reason="test-step")
        store.record_event(task["id"], "progress", "Yedinci adıma ulaşıldı.")

        store._INITIALIZED_DATABASE = None
        restored = store.get_task(task["id"])
        events = store.get_events(task["id"])
        checkpoints = store.list_checkpoints(task["id"])

        self.assertEqual(restored["step"], 7)
        self.assertEqual(restored["messages"][-1]["content"], "Uzun görev")
        self.assertEqual(events["events"][-1]["message"], "Yedinci adıma ulaşıldı.")
        self.assertEqual(checkpoints[0]["id"], checkpoint_id)
        self.assertNotEqual(checkpoint_id, task["id"])
        self.assertNotEqual(checkpoint_id, chat["id"])

    def test_recovery_requeues_running_tasks_from_persisted_state(self):
        chat = store.create_conversation()
        task = store.create_task(chat["id"], "Sistem yeniden başlatma testi")
        task["status"] = "running"
        task["messages"] = [{"role": "user", "content": "checkpoint"}]
        task["inflight_tool_call_id"] = "call-running"
        store.update_task(task, checkpoint=True, reason="tool-started")

        recovered = store.recover_interrupted_tasks()
        restored = store.get_task(task["id"])

        self.assertEqual(recovered, [task["id"]])
        self.assertEqual(restored["status"], "resuming")
        self.assertEqual(restored["messages"][0]["content"], "checkpoint")
        self.assertEqual(restored["inflight_tool_call_id"], "call-running")
        self.assertGreaterEqual(len(store.list_checkpoints(task["id"])), 2)

    def test_deleting_a_chat_cascades_through_messages_tasks_events_and_checkpoints(self):
        chat = store.create_conversation()
        task = store.create_task(chat["id"], "Silinecek görev")
        store.record_event(task["id"], "info", "Silinecek olay")
        task["messages"] = [{"role": "user", "content": "saved"}]
        store.update_task(task, checkpoint=True, reason="before-delete")

        store.delete_conversation(chat["id"])

        with self.assertRaises(FileNotFoundError):
            store.get_conversation(chat["id"])
        with self.assertRaises(FileNotFoundError):
            store.get_task(task["id"])
        self.assertEqual(store.list_conversations(), [])

    def test_legacy_json_jobs_and_events_migrate_without_removing_source(self):
        root = Path(self.temp.name)
        jobs = root / "jobs"
        events = root / "events"
        jobs.mkdir()
        events.mkdir()
        task_id = "12345678-1234-5678-1234-567812345678"
        job_path = jobs / f"{task_id}.json"
        job_path.write_text(
            '{"id":"' + task_id + '","app_id":"dyssh","prompt":"Legacy request",'
            '"status":"completed","reply":"Legacy response","created_at":"2026-01-01T00:00:00+00:00"}',
            encoding="utf-8",
        )
        (events / f"{task_id}.jsonl").write_text(
            '{"type":"progress","message":"Legacy progress"}\n', encoding="utf-8"
        )

        self.assertEqual(store.migrate_legacy(jobs, events), 1)
        task = store.get_task(task_id)
        chat = store.get_conversation(task["conversation_id"])

        self.assertEqual(task["status"], "completed")
        self.assertEqual([item["content"] for item in store.list_messages(chat["id"])],
                         ["Legacy request", "Legacy response"])
        self.assertEqual(store.get_events(task_id)["events"][0]["message"], "Legacy progress")
        self.assertTrue(job_path.exists())


if __name__ == "__main__":
    unittest.main()
