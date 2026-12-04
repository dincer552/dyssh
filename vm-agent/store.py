#!/usr/bin/env python3
"""Durable, conversation-scoped storage for DYSSH AI jobs."""

from __future__ import annotations

import json
import os
import sqlite3
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

ROOT = Path(os.environ.get("DYSSH_AI_DATA", "/var/lib/dyssh-ai"))
DATABASE = Path(os.environ.get("DYSSH_AI_DATABASE", ROOT / "state.sqlite3"))
_INITIALIZED_DATABASE: str | None = None


def now() -> str:
    return datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds")


@contextmanager
def _connect():
    DATABASE.parent.mkdir(mode=0o750, parents=True, exist_ok=True)
    connection = sqlite3.connect(DATABASE, timeout=30)
    connection.row_factory = sqlite3.Row
    connection.execute("PRAGMA foreign_keys = ON")
    connection.execute("PRAGMA busy_timeout = 30000")
    try:
        yield connection
        connection.commit()
    except Exception:
        connection.rollback()
        raise
    finally:
        connection.close()


def initialize() -> None:
    global _INITIALIZED_DATABASE
    if _INITIALIZED_DATABASE == str(DATABASE):
        return
    with _connect() as connection:
        connection.execute("PRAGMA journal_mode = WAL")
        connection.executescript(
            """
            CREATE TABLE IF NOT EXISTS conversations (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                memory_summary TEXT NOT NULL DEFAULT '',
                memory_through_id TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS messages (
                id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
                task_id TEXT,
                role TEXT NOT NULL CHECK(role IN ('user', 'assistant', 'system')),
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS messages_by_conversation
                ON messages(conversation_id, created_at, id);
            CREATE UNIQUE INDEX IF NOT EXISTS one_assistant_reply_per_task
                ON messages(task_id) WHERE task_id IS NOT NULL AND role = 'assistant';
            CREATE TABLE IF NOT EXISTS tasks (
                id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
                prompt TEXT NOT NULL,
                status TEXT NOT NULL,
                phase TEXT NOT NULL,
                progress TEXT NOT NULL,
                step INTEGER NOT NULL DEFAULT 0,
                plan_json TEXT NOT NULL DEFAULT '[]',
                messages_json TEXT NOT NULL DEFAULT '[]',
                tool_cursor INTEGER,
                inflight_tool_call_id TEXT,
                latest_checkpoint_id TEXT,
                cancel_requested INTEGER NOT NULL DEFAULT 0,
                reply TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                started_at TEXT,
                finished_at TEXT
            );
            CREATE INDEX IF NOT EXISTS tasks_by_conversation
                ON tasks(conversation_id, created_at);
            CREATE INDEX IF NOT EXISTS tasks_by_status
                ON tasks(status, created_at);
            CREATE TABLE IF NOT EXISTS task_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
                kind TEXT NOT NULL,
                message TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS events_by_task ON task_events(task_id, id);
            CREATE TABLE IF NOT EXISTS checkpoints (
                id TEXT PRIMARY KEY,
                task_id TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
                sequence INTEGER NOT NULL,
                state_json TEXT NOT NULL,
                summary TEXT NOT NULL,
                reason TEXT NOT NULL,
                created_at TEXT NOT NULL,
                UNIQUE(task_id, sequence)
            );
            """
        )
        columns = {
            row["name"] for row in connection.execute("PRAGMA table_info(tasks)")
        }
        additions = {
            "messages_json": "TEXT NOT NULL DEFAULT '[]'",
            "tool_cursor": "INTEGER",
            "inflight_tool_call_id": "TEXT",
            "latest_checkpoint_id": "TEXT",
        }
        for name, declaration in additions.items():
            if name not in columns:
                connection.execute(f"ALTER TABLE tasks ADD COLUMN {name} {declaration}")
        DATABASE.chmod(0o600)
    _INITIALIZED_DATABASE = str(DATABASE)


def _json(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), default=str)


def _row_dict(row: sqlite3.Row | None) -> dict[str, Any] | None:
    return dict(row) if row is not None else None


def _valid_title(title: str) -> str:
    if not isinstance(title, str):
        raise ValueError("Sohbet adı metin olmalı.")
    value = title.strip()
    if not value or len(value) > 80:
        raise ValueError("Sohbet adı 1-80 karakter olmalı.")
    return value


def _conversation(connection: sqlite3.Connection, conversation_id: str) -> sqlite3.Row:
    row = connection.execute(
        "SELECT * FROM conversations WHERE id = ?", (conversation_id,)
    ).fetchone()
    if row is None:
        raise FileNotFoundError("Sohbet bulunamadı.")
    return row


def _task(connection: sqlite3.Connection, task_id: str) -> sqlite3.Row:
    row = connection.execute("SELECT * FROM tasks WHERE id = ?", (task_id,)).fetchone()
    if row is None:
        raise FileNotFoundError("Görev bulunamadı.")
    return row


def _decode_task(row: sqlite3.Row) -> dict[str, Any]:
    result = dict(row)
    result["plan"] = json.loads(result.pop("plan_json") or "[]")
    result["messages"] = json.loads(result.pop("messages_json") or "[]")
    result["cancel_requested"] = bool(result["cancel_requested"])
    return result


def create_conversation(title: str = "Yeni sohbet") -> dict[str, Any]:
    initialize()
    conversation_id = str(uuid.uuid4())
    timestamp = now()
    with _connect() as connection:
        connection.execute(
            """
            INSERT INTO conversations(id, title, created_at, updated_at)
            VALUES(?, ?, ?, ?)
            """,
            (conversation_id, _valid_title(title), timestamp, timestamp),
        )
    return get_conversation(conversation_id)


def get_conversation(conversation_id: str) -> dict[str, Any]:
    initialize()
    with _connect() as connection:
        row = _conversation(connection, conversation_id)
        return dict(row)


def list_conversations() -> list[dict[str, Any]]:
    initialize()
    with _connect() as connection:
        rows = connection.execute(
            """
            SELECT c.id, c.title, c.created_at, c.updated_at,
                (SELECT content FROM messages m WHERE m.conversation_id = c.id
                 ORDER BY m.rowid DESC LIMIT 1) AS last_message,
                (SELECT COUNT(*) FROM tasks t WHERE t.conversation_id = c.id) AS task_count,
                (SELECT COUNT(*) FROM tasks t WHERE t.conversation_id = c.id
                 AND t.status IN ('queued', 'running', 'resuming')) AS active_task_count,
                (SELECT t.status FROM tasks t WHERE t.conversation_id = c.id
                 ORDER BY t.created_at DESC, t.rowid DESC LIMIT 1) AS latest_task_status
            FROM conversations c
            ORDER BY c.updated_at DESC, c.created_at DESC
            LIMIT 100
            """
        ).fetchall()
    result = [dict(row) for row in rows]
    for item in result:
        if item["last_message"]:
            item["last_message"] = item["last_message"][-300:]
    return result


def rename_conversation(conversation_id: str, title: str) -> dict[str, Any]:
    initialize()
    timestamp = now()
    with _connect() as connection:
        _conversation(connection, conversation_id)
        connection.execute(
            "UPDATE conversations SET title = ?, updated_at = ? WHERE id = ?",
            (_valid_title(title), timestamp, conversation_id),
        )
    return get_conversation(conversation_id)


def delete_conversation(conversation_id: str) -> None:
    initialize()
    with _connect() as connection:
        _conversation(connection, conversation_id)
        connection.execute("DELETE FROM conversations WHERE id = ?", (conversation_id,))


def add_message(
    conversation_id: str,
    role: str,
    content: str,
    task_id: str | None = None,
    connection: sqlite3.Connection | None = None,
) -> str:
    if role not in {"user", "assistant", "system"}:
        raise ValueError("Geçersiz konuşma rolü.")
    if not isinstance(content, str):
        raise ValueError("Mesaj içeriği metin olmalı.")
    message_id = str(uuid.uuid4())
    timestamp = now()

    def insert(db: sqlite3.Connection) -> None:
        _conversation(db, conversation_id)
        statement = "INSERT OR IGNORE" if role == "assistant" and task_id else "INSERT"
        db.execute(
            f"""
            {statement} INTO messages(id, conversation_id, task_id, role, content, created_at)
            VALUES(?, ?, ?, ?, ?, ?)
            """,
            (message_id, conversation_id, task_id, role, content, timestamp),
        )
        db.execute(
            "UPDATE conversations SET updated_at = ? WHERE id = ?",
            (timestamp, conversation_id),
        )
        if role == "assistant" and task_id:
            db.execute(
                """
                UPDATE messages SET content = ?, created_at = ?
                WHERE task_id = ? AND role = 'assistant'
                """,
                (content, timestamp, task_id),
            )

    if connection is not None:
        insert(connection)
    else:
        initialize()
        with _connect() as db:
            insert(db)
    return message_id


def conversation_context(
    conversation_id: str,
    limit: int = 12,
    exclude_task_id: str | None = None,
) -> dict[str, Any]:
    initialize()
    with _connect() as connection:
        row = _conversation(connection, conversation_id)
        messages = connection.execute(
            """
            SELECT id, role, content FROM messages
            WHERE conversation_id = ? AND (? IS NULL OR task_id IS NULL OR task_id != ?)
            ORDER BY rowid DESC LIMIT ?
            """,
            (conversation_id, exclude_task_id, exclude_task_id, max(1, min(limit, 40))),
        ).fetchall()
    return {
        "summary": row["memory_summary"],
        "messages": [
            {"id": message["id"], "role": message["role"], "content": message["content"]}
            for message in reversed(messages)
        ],
    }


def messages_for_summary(
    conversation_id: str,
    exclude_task_id: str | None = None,
    recent_limit: int = 12,
) -> dict[str, Any]:
    initialize()
    with _connect() as connection:
        conversation = _conversation(connection, conversation_id)
        recent = connection.execute(
            """
            SELECT rowid AS sequence FROM messages
            WHERE conversation_id = ? AND (? IS NULL OR task_id IS NULL OR task_id != ?)
            ORDER BY rowid DESC LIMIT 1 OFFSET ?
            """,
            (
                conversation_id,
                exclude_task_id,
                exclude_task_id,
                max(0, recent_limit - 1),
            ),
        ).fetchone()
        if recent is None:
            return {
                "summary": conversation["memory_summary"],
                "messages": [],
                "through_message_id": conversation["memory_through_id"],
            }
        through = connection.execute(
            """
            SELECT id FROM messages
            WHERE conversation_id = ? AND rowid <= ?
              AND (? IS NULL OR task_id IS NULL OR task_id != ?)
            ORDER BY rowid DESC LIMIT 1
            """,
            (conversation_id, recent["sequence"], exclude_task_id, exclude_task_id),
        ).fetchone()
        previous_sequence = 0
        if conversation["memory_through_id"]:
            previous = connection.execute(
                "SELECT rowid FROM messages WHERE id = ?",
                (conversation["memory_through_id"],),
            ).fetchone()
            if previous:
                previous_sequence = previous["rowid"]
        rows = connection.execute(
            """
            SELECT id, role, content FROM messages
            WHERE conversation_id = ? AND rowid > ? AND rowid <= ?
              AND (? IS NULL OR task_id IS NULL OR task_id != ?)
            ORDER BY rowid
            """,
            (
                conversation_id,
                previous_sequence,
                recent["sequence"],
                exclude_task_id,
                exclude_task_id,
            ),
        ).fetchall()
    return {
        "summary": conversation["memory_summary"],
        "messages": [dict(row) for row in rows],
        "through_message_id": through["id"] if through else None,
    }


def save_conversation_summary(
    conversation_id: str, summary: str, through_message_id: str | None
) -> None:
    initialize()
    with _connect() as connection:
        connection.execute(
            """
            UPDATE conversations
            SET memory_summary = ?, memory_through_id = ?, updated_at = ?
            WHERE id = ?
            """,
            (summary[:12_000], through_message_id, now(), conversation_id),
        )


def list_messages(conversation_id: str, limit: int = 200) -> list[dict[str, Any]]:
    initialize()
    with _connect() as connection:
        _conversation(connection, conversation_id)
        rows = connection.execute(
            """
            SELECT id, task_id, role, content, created_at FROM messages
            WHERE conversation_id = ?
            ORDER BY created_at, rowid LIMIT ?
            """,
            (conversation_id, max(1, min(limit, 1000))),
        ).fetchall()
    return [dict(row) for row in rows]


def message_page(
    conversation_id: str,
    *,
    before: int | None = None,
    limit: int = 8,
) -> dict[str, Any]:
    initialize()
    page_size = max(1, min(limit, 8))
    with _connect() as connection:
        _conversation(connection, conversation_id)
        if before is None:
            rows = connection.execute(
                """
                SELECT rowid AS cursor, id, task_id, role, content, created_at
                FROM messages WHERE conversation_id = ?
                ORDER BY rowid DESC LIMIT ?
                """,
                (conversation_id, page_size + 1),
            ).fetchall()
        else:
            rows = connection.execute(
                """
                SELECT rowid AS cursor, id, task_id, role, content, created_at
                FROM messages WHERE conversation_id = ? AND rowid < ?
                ORDER BY rowid DESC LIMIT ?
                """,
                (conversation_id, before, page_size + 1),
            ).fetchall()
    has_more = len(rows) > page_size
    page = list(reversed(rows[:page_size]))
    items = [dict(row) for row in page]
    return {
        "messages": items,
        "has_more": has_more,
        "before": items[0]["cursor"] if items and has_more else None,
    }


def create_task(conversation_id: str, prompt: str) -> dict[str, Any]:
    initialize()
    task_id = str(uuid.uuid4())
    timestamp = now()
    with _connect() as connection:
        _conversation(connection, conversation_id)
        connection.execute(
            """
            INSERT INTO tasks(
                id, conversation_id, prompt, status, phase, progress,
                created_at, updated_at
            ) VALUES(?, ?, ?, 'queued', 'queued', ?, ?, ?)
            """,
            (task_id, conversation_id, prompt, "Görev kuyruğa alındı.", timestamp, timestamp),
        )
        add_message(connection=connection, conversation_id=conversation_id,
                    task_id=task_id, role="user", content=prompt)
        add_event(connection, task_id, "status", "Görev kuyruğa alındı.")
        _save_checkpoint(
            connection,
            task_id,
            {"messages": [], "step": 0, "phase": "queued"},
            "Görev ilk kez kaydedildi.",
            "created",
        )
    return get_task(task_id)


def get_task(task_id: str) -> dict[str, Any]:
    initialize()
    with _connect() as connection:
        return _decode_task(_task(connection, task_id))


def queued_tasks() -> list[dict[str, Any]]:
    initialize()
    with _connect() as connection:
        rows = connection.execute(
            "SELECT * FROM tasks WHERE status IN ('queued', 'resuming') ORDER BY created_at, id"
        ).fetchall()
    return [_decode_task(row) for row in rows]


def list_tasks(conversation_id: str, limit: int = 30) -> list[dict[str, Any]]:
    initialize()
    with _connect() as connection:
        _conversation(connection, conversation_id)
        rows = connection.execute(
            """
            SELECT id, conversation_id, prompt, status, phase, progress, step,
                latest_checkpoint_id, cancel_requested, substr(reply, -300) AS reply_preview, created_at, updated_at,
                started_at, finished_at
            FROM tasks WHERE conversation_id = ?
            ORDER BY created_at DESC LIMIT ?
            """,
            (conversation_id, max(1, min(limit, 100))),
        ).fetchall()
    result = []
    for row in rows:
        item = dict(row)
        item["cancel_requested"] = bool(item["cancel_requested"])
        item["prompt"] = item["prompt"][:300]
        result.append(item)
    return result


def list_recent_tasks(limit: int = 50) -> list[dict[str, Any]]:
    initialize()
    with _connect() as connection:
        rows = connection.execute(
            """
            SELECT id, conversation_id, prompt, status, phase, progress, step,
                latest_checkpoint_id, reply, created_at, updated_at
            FROM tasks ORDER BY created_at DESC LIMIT ?
            """,
            (max(1, min(limit, 100)),),
        ).fetchall()
    return [dict(row) for row in rows]


def update_task(
    task: dict[str, Any],
    *,
    checkpoint: bool = False,
    reason: str = "state",
) -> str | None:
    initialize()
    timestamp = now()
    checkpoint_id = None
    with _connect() as connection:
        _task(connection, task["id"])
        connection.execute(
            """
            UPDATE tasks SET status = ?, phase = ?, progress = ?, step = ?,
                plan_json = ?, messages_json = ?, tool_cursor = ?,
                inflight_tool_call_id = ?, cancel_requested = ?, reply = ?,
                updated_at = ?, started_at = ?, finished_at = ?
            WHERE id = ?
            """,
            (
                task.get("status", "queued"),
                task.get("phase", "queued"),
                task.get("progress", ""),
                int(task.get("step", 0)),
                _json(task.get("plan", [])),
                _json(task.get("messages", [])),
                task.get("tool_cursor"),
                task.get("inflight_tool_call_id"),
                int(bool(task.get("cancel_requested", False))),
                task.get("reply", ""),
                timestamp,
                task.get("started_at"),
                task.get("finished_at"),
                task["id"],
            ),
        )
        if checkpoint:
            checkpoint_state = {
                key: task.get(key) for key in (
                    "status", "phase", "progress", "step", "plan", "messages",
                    "tool_cursor", "inflight_tool_call_id", "cancel_requested", "reply",
                )
            }
            checkpoint_id = _save_checkpoint(
                connection, task["id"], checkpoint_state,
                task.get("progress", ""), reason
            )
    if checkpoint_id:
        task["latest_checkpoint_id"] = checkpoint_id
    task["updated_at"] = timestamp
    return checkpoint_id


def add_event(
    connection: sqlite3.Connection,
    task_id: str,
    kind: str,
    message: str,
) -> int:
    cursor = connection.execute(
        "INSERT INTO task_events(task_id, kind, message, created_at) VALUES(?, ?, ?, ?)",
        (task_id, kind[:40], message[:18_000], now()),
    )
    return int(cursor.lastrowid)


def record_event(task_id: str, kind: str, message: str) -> int:
    initialize()
    with _connect() as connection:
        _task(connection, task_id)
        return add_event(connection, task_id, kind, message)


def get_events(task_id: str, after: int = 0, limit: int = 10) -> dict[str, Any]:
    initialize()
    with _connect() as connection:
        _task(connection, task_id)
        rows = connection.execute(
            """
            SELECT id, kind AS type, message, created_at AS time FROM task_events
            WHERE task_id = ? AND id > ? ORDER BY id LIMIT ?
            """,
            (task_id, max(0, after), max(1, min(limit, 20))),
        ).fetchall()
        count = connection.execute(
            "SELECT COALESCE(MAX(id), 0) FROM task_events WHERE task_id = ?",
            (task_id,),
        ).fetchone()[0]
    events = [dict(row) for row in rows]
    for item in events:
        if len(item["message"]) > 1200:
            item["message"] = item["message"][-1200:]
            item["truncated"] = True
    return {"events": events, "event_count": int(count)}


def _save_checkpoint(
    connection: sqlite3.Connection,
    task_id: str,
    state: Any,
    summary: str,
    reason: str,
) -> str:
    sequence = connection.execute(
        "SELECT COALESCE(MAX(sequence), 0) + 1 FROM checkpoints WHERE task_id = ?",
        (task_id,),
    ).fetchone()[0]
    checkpoint_id = str(uuid.uuid4())
    timestamp = now()
    connection.execute(
        """
        INSERT INTO checkpoints(id, task_id, sequence, state_json, summary, reason, created_at)
        VALUES(?, ?, ?, ?, ?, ?, ?)
        """,
        (checkpoint_id, task_id, sequence, _json(state), summary[:2000], reason[:80], timestamp),
    )
    connection.execute(
        "UPDATE tasks SET latest_checkpoint_id = ? WHERE id = ?",
        (checkpoint_id, task_id),
    )
    return checkpoint_id


def list_checkpoints(task_id: str) -> list[dict[str, Any]]:
    initialize()
    with _connect() as connection:
        _task(connection, task_id)
        rows = connection.execute(
            """
            SELECT id, task_id, sequence, summary, reason, created_at
            FROM checkpoints WHERE task_id = ? ORDER BY sequence DESC LIMIT 100
            """,
            (task_id,),
        ).fetchall()
    return [dict(row) for row in rows]


def request_cancel(task_id: str) -> dict[str, Any]:
    initialize()
    with _connect() as connection:
        row = _task(connection, task_id)
        if row["status"] in {"completed", "failed", "cancelled"}:
            return {"id": task_id, "status": row["status"]}
        connection.execute(
            "UPDATE tasks SET cancel_requested = 1, updated_at = ? WHERE id = ?",
            (now(), task_id),
        )
        add_event(connection, task_id, "status", "Kullanıcı görev durdurma istedi.")
    return {"id": task_id, "status": "cancellation_requested"}


def resume_task(task_id: str) -> dict[str, Any]:
    initialize()
    with _connect() as connection:
        row = _task(connection, task_id)
        if row["status"] == "completed":
            raise ValueError("Tamamlanan görev devam ettirilemez.")
        if row["status"] == "running":
            raise ValueError("Çalışan görev zaten devam ediyor.")
        legacy_checkpoint = connection.execute(
            """
            SELECT reason FROM checkpoints WHERE task_id = ?
            ORDER BY sequence DESC LIMIT 1
            """,
            (task_id,),
        ).fetchone()
        if legacy_checkpoint and legacy_checkpoint["reason"] == "legacy_import_no_state":
            raise ValueError(
                "Bu eski görevde araç checkpoint'i yok. Önce VM durumunu inceleyip yeni görev oluştur."
            )
        connection.execute(
            """
            UPDATE tasks SET status = 'resuming', phase = 'resuming',
                progress = 'Kullanıcı görevin son checkpoint''ten devam etmesini istedi.',
                cancel_requested = 0, finished_at = NULL, updated_at = ?
            WHERE id = ?
            """,
            (now(), task_id),
        )
        add_event(connection, task_id, "status", "Görev son kayıtlı checkpoint'ten kuyruğa alındı.")
    return get_task(task_id)


def delete_task(task_id: str) -> None:
    initialize()
    with _connect() as connection:
        _task(connection, task_id)
        connection.execute("DELETE FROM messages WHERE task_id = ?", (task_id,))
        connection.execute("DELETE FROM tasks WHERE id = ?", (task_id,))


def recover_interrupted_tasks() -> list[str]:
    initialize()
    recovered: list[str] = []
    with _connect() as connection:
        rows = connection.execute(
            "SELECT id, messages_json, progress FROM tasks WHERE status = 'running'"
        ).fetchall()
        for row in rows:
            connection.execute(
                """
                UPDATE tasks SET status = 'resuming', phase = 'resuming',
                    progress = ?, cancel_requested = 0, updated_at = ?
                WHERE id = ?
                """,
                ("Servis yeniden başladı; son checkpoint kurtarılıyor.", now(), row["id"]),
            )
            _save_checkpoint(
                connection,
                row["id"],
                {
                    "messages": json.loads(row["messages_json"] or "[]"),
                    "recovery": "inflight tool outcome is unknown",
                },
                "Servis yeniden başladı; çalıştırılmamış/yarım kalmış araç adımı doğrulanacak.",
                "service_recovery",
            )
            add_event(
                connection,
                row["id"],
                "progress",
                "Servis yeniden başladı. Son checkpoint'ten devam ediliyor; yarım kalmış komut önce doğrulanacak.",
            )
            recovered.append(row["id"])
    return recovered


def migrate_legacy(jobs_dir: Path, events_dir: Path) -> int:
    initialize()
    migrated = 0
    for path in sorted(jobs_dir.glob("*.json")) if jobs_dir.exists() else []:
        try:
            legacy = json.loads(path.read_text(encoding="utf-8"))
            task_id = str(legacy["id"])
            conversation_id = str(uuid.uuid5(uuid.NAMESPACE_URL, "dyssh:" + str(legacy.get("app_id", "dyssh"))))
            timestamp = str(legacy.get("created_at") or now())
            prompt = str(legacy.get("prompt") or "Önceki DYSSH görevi")
            original_status = legacy.get("status", "interrupted")
            status = original_status
            if status in {"running", "interrupted"}:
                status = "failed"
                legacy["progress"] = "Eski görevde kurtarılabilir checkpoint yok; VM durumu doğrulanmalı."
                legacy["reply"] = legacy["progress"]
                legacy["finished_at"] = now()
            if status not in {"queued", "completed", "failed", "cancelled"}:
                status = "failed"
            with _connect() as connection:
                exists = connection.execute("SELECT 1 FROM tasks WHERE id = ?", (task_id,)).fetchone()
                if exists:
                    continue
                connection.execute(
                    """
                    INSERT OR IGNORE INTO conversations(id, title, created_at, updated_at)
                    VALUES(?, 'Önceki görevler', ?, ?)
                    """,
                    (conversation_id, timestamp, now()),
                )
                connection.execute(
                    """
                    INSERT INTO tasks(
                        id, conversation_id, prompt, status, phase, progress, step,
                        plan_json, messages_json, cancel_requested, reply, created_at,
                        updated_at, started_at, finished_at
                    ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, '[]', 0, ?, ?, ?, ?, ?)
                    """,
                    (
                        task_id, conversation_id, prompt, status,
                        legacy.get("phase", status), legacy.get("progress", ""),
                        int(legacy.get("step", 0)), _json(legacy.get("plan", [])),
                        str(legacy.get("reply", "")), timestamp,
                        str(legacy.get("updated_at") or timestamp),
                        legacy.get("started_at"), legacy.get("finished_at"),
                    ),
                )
                add_message(
                    conversation_id, "user", prompt, task_id, connection=connection
                )
                reply = str(legacy.get("reply") or "")
                if status == "completed" and reply:
                    add_message(
                        conversation_id, "assistant", reply, task_id, connection=connection
                    )
                events_path = events_dir / f"{task_id}.jsonl"
                if events_path.is_file():
                    for line in events_path.read_text(encoding="utf-8", errors="replace").splitlines():
                        try:
                            item = json.loads(line)
                            add_event(connection, task_id, str(item.get("type", "info")),
                                      str(item.get("message", "")))
                        except (json.JSONDecodeError, TypeError):
                            continue
                if status == "queued":
                    add_event(connection, task_id, "progress", "Önceki görev son checkpoint olmadan aktarıldı; güvenli başlangıçtan devam edecek.")
                _save_checkpoint(
                    connection,
                    task_id,
                    {"messages": [], "legacy_import": True},
                    "JSON görev arşivinden SQLite'a aktarıldı.",
                    "legacy_import_no_state"
                    if original_status not in {"queued", "completed"}
                    else "legacy_import",
                )
            migrated += 1
        except (OSError, ValueError, KeyError, TypeError, json.JSONDecodeError) as error:
            print(f"Skipping malformed legacy DYSSH task {path.name}: {type(error).__name__}.", flush=True)
            continue
    return migrated
