"""Narrow, repository-scoped GitHub App access for DYSSH tasks."""
from __future__ import annotations

import base64
import datetime
import io
import json
import os
import re
import shutil
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path, PurePosixPath

API = "https://api.github.com"
KEY_PATH = Path("/etc/dyssh-ai/github-app.pem")
MAX_JSON_BYTES = 4_000_000
MAX_LOG_ARCHIVE_BYTES = 8_000_000
MAX_LOG_TEXT_CHARS = 30_000
MAX_FILE_BYTES = 100_000
MAX_CHANGE_BYTES = 300_000
MAX_CHANGE_FILES = 20
BLOCKED_PATH_PARTS = {
    ".git", ".ssh", ".aws", ".azure", ".env", "secret", "secrets",
    "credential", "credentials", "key", "private_key", "private-key",
    "github-app.pem", "authorized_keys", "id_rsa", "id_ed25519",
}


class GitHubAppError(RuntimeError):
    def __init__(self, message: str, status: int | None = None):
        super().__init__(message)
        self.status = status


def _b64url(value: bytes) -> str:
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode("ascii")


def _credentials(config: dict[str, str]) -> tuple[str, str, str]:
    app_id = config.get("GITHUB_APP_ID", "").strip()
    installation_id = config.get("GITHUB_APP_INSTALLATION_ID", "").strip()
    owner = config.get("GITHUB_APP_OWNER", "").strip().lower()
    if not re.fullmatch(r"\d{1,20}", app_id) or not re.fullmatch(r"\d{1,20}", installation_id):
        raise GitHubAppError("GitHub App sunucu ayarları eksik veya geçersiz.")
    if not re.fullmatch(r"[a-z0-9-]{1,39}", owner):
        raise GitHubAppError("GitHub App depo sahibi ayarı geçersiz.")
    if KEY_PATH.is_symlink() or not KEY_PATH.is_file():
        raise GitHubAppError("GitHub App private key VM'de bulunamadı.")
    try:
        info = KEY_PATH.stat()
    except OSError:
        raise GitHubAppError("GitHub App private key güvenli biçimde okunamıyor.") from None
    if info.st_uid != os.geteuid() or info.st_mode & 0o777 != 0o600:
        raise GitHubAppError("GitHub App private key izinleri 0600 olmalı.")
    return app_id, installation_id, owner


def _app_jwt(config: dict[str, str]) -> str:
    app_id, _, _ = _credentials(config)
    openssl = shutil.which("openssl")
    if not openssl:
        raise GitHubAppError("VM'de OpenSSL bulunamadı; GitHub App doğrulaması yapılamıyor.")
    now = int(time.time())
    header = _b64url(json.dumps({"alg": "RS256", "typ": "JWT"}, separators=(",", ":")).encode())
    payload = _b64url(json.dumps(
        {"iat": now - 60, "exp": now + 540, "iss": app_id},
        separators=(",", ":"),
    ).encode())
    signing_input = f"{header}.{payload}".encode("ascii")
    try:
        result = subprocess.run(
            [openssl, "dgst", "-sha256", "-sign", str(KEY_PATH), "-binary"],
            input=signing_input,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            timeout=10,
            check=True,
        )
    except (OSError, subprocess.SubprocessError):
        raise GitHubAppError("GitHub App JWT imzalanamadı; private key kontrol edilmeli.") from None
    return f"{header}.{payload}.{_b64url(result.stdout)}"


def _request(
    path: str,
    token: str,
    *,
    method: str = "GET",
    body: dict | None = None,
    max_bytes: int = MAX_JSON_BYTES,
) -> tuple[int, bytes]:
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    request = urllib.request.Request(
        API + path,
        data=data,
        method=method,
        headers={
            "Authorization": "Bearer " + token,
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "DYSSH-GitHub-App",
            "Content-Type": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            payload = response.read(max_bytes + 1)
            if len(payload) > max_bytes:
                raise GitHubAppError("GitHub yanıtı izin verilen boyutu aşıyor.")
            return response.status, payload
    except urllib.error.HTTPError as error:
        raise GitHubAppError(
            f"GitHub API isteği reddedildi (HTTP {error.code}); App izinlerini ve depo kapsamını kontrol et.",
            error.code,
        ) from None
    except (urllib.error.URLError, TimeoutError, OSError):
        raise GitHubAppError("GitHub API bağlantısı başarısız veya zaman aşımına uğradı.") from None


def _json_request(path: str, token: str, **kwargs) -> dict:
    _, payload = _request(path, token, **kwargs)
    try:
        result = json.loads(payload.decode("utf-8")) if payload else {}
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise GitHubAppError("GitHub API geçersiz JSON yanıtı döndürdü.") from None
    if not isinstance(result, dict):
        raise GitHubAppError("GitHub API yanıt biçimi geçersiz.")
    return result


def _installation_token(
    config: dict[str, str],
    *,
    repository: str | None,
    permissions: dict[str, str],
) -> str:
    _, installation_id, owner = _credentials(config)
    jwt = _app_jwt(config)
    installation = _json_request(f"/app/installations/{installation_id}", jwt)
    installed_owner = (installation.get("account") or {}).get("login", "")
    if not isinstance(installed_owner, str) or installed_owner.lower() != owner:
        raise GitHubAppError("GitHub App installation hesabı yapılandırılmış depo sahibiyle eşleşmiyor.")
    body: dict = {
        "permissions": permissions,
        "expires_at": (
            datetime.datetime.now(datetime.timezone.utc)
            + datetime.timedelta(minutes=10)
        ).isoformat(timespec="seconds").replace("+00:00", "Z"),
    }
    if repository:
        if not isinstance(repository, str) or not re.fullmatch(r"[A-Za-z0-9_.-]{1,100}", repository):
            raise GitHubAppError("GitHub depo adı geçersiz.")
        body["repositories"] = [repository]
    result = _json_request(
        f"/app/installations/{installation_id}/access_tokens",
        jwt,
        method="POST",
        body=body,
    )
    token = result.get("token")
    if not isinstance(token, str) or not token:
        raise GitHubAppError("GitHub App installation token alınamadı.")
    return token


def _repo_token(
    config: dict[str, str],
    owner: str,
    repository: str,
    permissions: dict[str, str],
) -> tuple[str, str]:
    _, _, allowed_owner = _credentials(config)
    if not isinstance(owner, str) or owner.lower() != allowed_owner:
        raise GitHubAppError("Yalnızca App sahibine ait izinli depolara erişilebilir.")
    if not isinstance(repository, str) or not re.fullmatch(r"[A-Za-z0-9_.-]{1,100}", repository):
        raise GitHubAppError("GitHub depo adı geçersiz.")
    token = _installation_token(config, repository=repository, permissions=permissions)
    return token, f"{urllib.parse.quote(owner, safe='')}/{urllib.parse.quote(repository, safe='')}"


def list_repositories(config: dict[str, str]) -> dict:
    _, _, owner = _credentials(config)
    token = _installation_token(config, repository=None, permissions={"metadata": "read"})
    repositories = []
    for page in range(1, 11):
        result = _json_request(
            f"/installation/repositories?per_page=100&page={page}",
            token,
        )
        batch = result.get("repositories", [])
        if not isinstance(batch, list):
            raise GitHubAppError("GitHub depo listesi geçersiz.")
        for item in batch:
            if not isinstance(item, dict) or (item.get("owner") or {}).get("login", "").lower() != owner:
                continue
            repositories.append({
                "name": item.get("full_name", ""),
                "private": bool(item.get("private")),
                "default_branch": item.get("default_branch", ""),
            })
        if len(batch) < 100:
            break
    return {"repositories": repositories, "count": len(repositories), "owner": owner}


def _safe_repo_path(raw: str, *, write: bool = False) -> str:
    if not isinstance(raw, str) or not raw or len(raw) > 500 or "\\" in raw:
        raise GitHubAppError("GitHub dosya yolu geçersiz.")
    path = PurePosixPath(raw)
    if path.is_absolute() or any(part in {"", ".", ".."} for part in path.parts):
        raise GitHubAppError("GitHub dosya yolu depo dışına çıkamaz.")
    normalized = path.as_posix()
    lowered_parts = [part.lower() for part in path.parts]
    if any(
        part in BLOCKED_PATH_PARTS
        or part.endswith((".pem", ".key", ".p12", ".pfx", ".jks", ".keystore"))
        or part.startswith(".env.")
        for part in lowered_parts
    ):
        raise GitHubAppError("Gizli kimlik bilgisi veya güvenlik dosyalarına erişim engellendi.")
    if write and ".github" in lowered_parts:
        raise GitHubAppError("AI değişiklikleri GitHub Actions/workflow dosyalarına yazamaz.")
    return normalized


def _encoded_path(path: str) -> str:
    return "/".join(urllib.parse.quote(part, safe="") for part in path.split("/"))


def read_file(
    config: dict[str, str],
    owner: str,
    repository: str,
    path: str,
    ref: str | None = None,
) -> dict:
    safe_path = _safe_repo_path(path)
    token, repo = _repo_token(
        config, owner, repository, {"contents": "read", "metadata": "read"}
    )
    query = "?ref=" + urllib.parse.quote(ref, safe="") if ref else ""
    result = _json_request(
        f"/repos/{repo}/contents/{_encoded_path(safe_path)}{query}",
        token,
    )
    if result.get("type") != "file" or not isinstance(result.get("content"), str):
        raise GitHubAppError("İstenen GitHub yolu normal bir metin dosyası değil.")
    try:
        content = base64.b64decode(result["content"], validate=False)
        if len(content) > MAX_FILE_BYTES:
            raise GitHubAppError("GitHub dosyası 100 KB sınırını aşıyor.")
        text = content.decode("utf-8")
    except UnicodeDecodeError:
        raise GitHubAppError("İstenen GitHub dosyası UTF-8 metin değil.") from None
    return {"path": safe_path, "sha": result.get("sha"), "content": text}


def list_files(
    config: dict[str, str],
    owner: str,
    repository: str,
    ref: str | None = None,
    path_prefix: str = "",
) -> dict:
    prefix = _safe_repo_path(path_prefix) if path_prefix else ""
    token, repo = _repo_token(
        config, owner, repository, {"contents": "read", "metadata": "read"}
    )
    metadata = _json_request(f"/repos/{repo}", token)
    branch = ref or metadata.get("default_branch")
    if not isinstance(branch, str) or not branch:
        raise GitHubAppError("Depo varsayılan dalı alınamadı.")
    encoded_branch = urllib.parse.quote(branch, safe="")
    tree = _json_request(
        f"/repos/{repo}/git/trees/{encoded_branch}?recursive=1",
        token,
    )
    items = tree.get("tree", [])
    if not isinstance(items, list):
        raise GitHubAppError("GitHub dosya ağacı geçersiz.")
    filtered = [
        {"path": item.get("path"), "type": item.get("type"), "size": item.get("size")}
        for item in items
        if isinstance(item, dict)
        and isinstance(item.get("path"), str)
        and (not prefix or item["path"] == prefix or item["path"].startswith(prefix.rstrip("/") + "/"))
        and _is_readable_path(item.get("path"))
    ]
    return {
        "owner": owner,
        "repository": repository,
        "branch": branch,
        "files": filtered[:2000],
        "truncated": bool(tree.get("truncated")) or len(filtered) > 2000,
    }


def _is_readable_path(path: str) -> bool:
    try:
        _safe_repo_path(path)
        return True
    except GitHubAppError:
        return False


def actions_runs(config: dict[str, str], owner: str, repository: str) -> dict:
    token, repo = _repo_token(
        config, owner, repository, {"actions": "read", "metadata": "read"}
    )
    result = _json_request(f"/repos/{repo}/actions/runs?per_page=10", token)
    runs = result.get("workflow_runs", [])
    return {
        "owner": owner,
        "repository": repository,
        "runs": [
            {
                "id": item.get("id"),
                "name": item.get("name"),
                "event": item.get("event"),
                "status": item.get("status"),
                "conclusion": item.get("conclusion"),
                "branch": item.get("head_branch"),
                "created_at": item.get("created_at"),
                "url": item.get("html_url"),
            }
            for item in runs[:10]
            if isinstance(item, dict)
        ],
    }


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _extract_action_logs(archive: bytes) -> str:
    if not zipfile.is_zipfile(io.BytesIO(archive)):
        return archive.decode("utf-8-sig", errors="replace")
    try:
        with zipfile.ZipFile(io.BytesIO(archive)) as bundle:
            names = [name for name in bundle.namelist() if not name.endswith("/")][:100]
            texts = []
            total = 0
            for name in names:
                total += bundle.getinfo(name).file_size
                if total > 5_000_000:
                    break
                texts.append(bundle.read(name).decode("utf-8", errors="replace"))
    except (zipfile.BadZipFile, OSError, KeyError, RuntimeError):
        raise GitHubAppError("GitHub Actions log arşivi okunamadı.") from None
    return "\n".join(texts)


def action_logs(config: dict[str, str], owner: str, repository: str, job_id: int) -> dict:
    if not isinstance(job_id, int) or isinstance(job_id, bool) or job_id <= 0:
        raise GitHubAppError("Actions job ID geçersiz.")
    token, repo = _repo_token(
        config, owner, repository, {"actions": "read", "metadata": "read"}
    )
    request = urllib.request.Request(
        f"{API}/repos/{repo}/actions/jobs/{job_id}/logs",
        headers={
            "Authorization": "Bearer " + token,
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "DYSSH-GitHub-App",
        },
    )
    opener = urllib.request.build_opener(_NoRedirect)
    try:
        response = opener.open(request, timeout=30)
        with response:
            archive = response.read(MAX_LOG_ARCHIVE_BYTES + 1)
    except urllib.error.HTTPError as error:
        if error.code not in {301, 302, 303, 307, 308}:
            raise GitHubAppError(f"GitHub Actions log isteği reddedildi (HTTP {error.code}).", error.code) from None
        location = error.headers.get("Location", "")
        parsed = urllib.parse.urlparse(location)
        if parsed.scheme != "https" or not (
            parsed.hostname
            and (
                parsed.hostname.endswith(".actions.githubusercontent.com")
                or parsed.hostname.endswith(".blob.core.windows.net")
                or parsed.hostname.endswith(".githubusercontent.com")
            )
        ):
            raise GitHubAppError("Actions log yönlendirmesi güvenli bir GitHub alan adına ait değil.")
        try:
            with urllib.request.urlopen(location, timeout=30) as response:
                archive = response.read(MAX_LOG_ARCHIVE_BYTES + 1)
        except (urllib.error.URLError, TimeoutError, OSError):
            raise GitHubAppError("Actions log arşivi indirilemedi.") from None
    except (urllib.error.URLError, TimeoutError, OSError):
        raise GitHubAppError("Actions log isteği başarısız veya zaman aşımına uğradı.") from None
    if len(archive) > MAX_LOG_ARCHIVE_BYTES:
        raise GitHubAppError("Actions log arşivi 8 MB sınırını aşıyor.")
    return {
        "job_id": job_id,
        "logs": _extract_action_logs(archive)[-MAX_LOG_TEXT_CHARS:],
    }


def _validate_changes(files: object) -> list[dict[str, str]]:
    if not isinstance(files, list) or not files or len(files) > MAX_CHANGE_FILES:
        raise GitHubAppError(f"Bir değişiklikte 1-{MAX_CHANGE_FILES} metin dosyası olmalı.")
    result = []
    seen = set()
    total = 0
    for item in files:
        if not isinstance(item, dict):
            raise GitHubAppError("Dosya değişikliği biçimi geçersiz.")
        path = _safe_repo_path(item.get("path"), write=True)
        content = item.get("content")
        if not isinstance(content, str) or len(content.encode("utf-8")) > MAX_FILE_BYTES:
            raise GitHubAppError("Değişiklik dosyası metin olmalı ve 100 KB'ı aşmamalı.")
        if path in seen:
            raise GitHubAppError("Aynı dosya bir değişiklikte iki kez yer alamaz.")
        seen.add(path)
        total += len(content.encode("utf-8"))
        if total > MAX_CHANGE_BYTES:
            raise GitHubAppError("Toplam değişiklik boyutu 300 KB sınırını aşıyor.")
        result.append({"path": path, "content": content})
    return result


def commit_files(
    config: dict[str, str],
    owner: str,
    repository: str,
    task_id: str,
    message: str,
    files: object,
) -> dict:
    if not re.fullmatch(r"[a-f0-9-]{36}", task_id):
        raise GitHubAppError("Görev kimliği geçersiz; AI dalı oluşturulamadı.")
    if not isinstance(message, str) or not message.strip() or len(message) > 120:
        raise GitHubAppError("Commit açıklaması 1-120 karakter olmalı.")
    changes = _validate_changes(files)
    token, repo = _repo_token(
        config, owner, repository, {"contents": "write", "metadata": "read"}
    )
    metadata = _json_request(f"/repos/{repo}", token)
    default_branch = metadata.get("default_branch")
    if not isinstance(default_branch, str) or not default_branch:
        raise GitHubAppError("Deponun varsayılan dalı alınamadı.")
    branch = "dyssh-ai/" + task_id
    encoded_branch = urllib.parse.quote(branch, safe="")
    try:
        ref = _json_request(f"/repos/{repo}/git/ref/heads/{encoded_branch}", token)
        parent_sha = ref.get("object", {}).get("sha")
        if not isinstance(parent_sha, str):
            raise GitHubAppError("Mevcut AI dalının commit'i okunamadı.")
    except GitHubAppError as error:
        if error.status != 404:
            raise
        base_ref = urllib.parse.quote(f"heads/{default_branch}", safe="")
        base = _json_request(f"/repos/{repo}/git/ref/{base_ref}", token)
        parent_sha = base.get("object", {}).get("sha")
        if not isinstance(parent_sha, str):
            raise GitHubAppError("Varsayılan dalın son commit'i alınamadı.")

    parent = _json_request(f"/repos/{repo}/git/commits/{parent_sha}", token)
    base_tree = parent.get("tree", {}).get("sha")
    if not isinstance(base_tree, str):
        raise GitHubAppError("GitHub kaynak ağacı alınamadı.")
    tree_entries = []
    for item in changes:
        blob = _json_request(
            f"/repos/{repo}/git/blobs",
            token,
            method="POST",
            body={"content": item["content"], "encoding": "utf-8"},
        )
        blob_sha = blob.get("sha")
        if not isinstance(blob_sha, str):
            raise GitHubAppError("Değişiklik blob'u GitHub'a kaydedilemedi.")
        tree_entries.append({
            "path": item["path"],
            "mode": "100644",
            "type": "blob",
            "sha": blob_sha,
        })
    tree = _json_request(
        f"/repos/{repo}/git/trees",
        token,
        method="POST",
        body={"base_tree": base_tree, "tree": tree_entries},
    )
    tree_sha = tree.get("sha")
    if not isinstance(tree_sha, str):
        raise GitHubAppError("GitHub commit ağacı oluşturulamadı.")
    commit = _json_request(
        f"/repos/{repo}/git/commits",
        token,
        method="POST",
        body={
            "message": message.strip(),
            "tree": tree_sha,
            "parents": [parent_sha],
        },
    )
    commit_sha = commit.get("sha")
    if not isinstance(commit_sha, str):
        raise GitHubAppError("GitHub commit'i oluşturulamadı.")
    try:
        _json_request(
            f"/repos/{repo}/git/refs",
            token,
            method="POST",
            body={"ref": "refs/heads/" + branch, "sha": commit_sha},
        )
    except GitHubAppError as error:
        if error.status != 422:
            raise
        _json_request(
            f"/repos/{repo}/git/refs/heads/{encoded_branch}",
            token,
            method="PATCH",
            body={"sha": commit_sha, "force": False},
        )
    return {
        "owner": owner,
        "repository": repository,
        "base_branch": default_branch,
        "branch": branch,
        "commit": commit_sha,
        "url": f"https://github.com/{owner}/{repository}/tree/{urllib.parse.quote(branch, safe='/')}",
        "files_changed": len(changes),
    }
