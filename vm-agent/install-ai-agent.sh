#!/usr/bin/env bash
set -Eeuo pipefail

REPO="dincer552/dyssh"
REF="${DYSSH_AI_REF:-main}"
RAW="https://raw.githubusercontent.com/${REPO}/${REF}/vm-agent"
APP_DIR="/opt/dyssh-ai"
DATA_DIR="/var/lib/dyssh-ai"
CONFIG_DIR="/etc/dyssh-ai"
SERVICE="/etc/systemd/system/dyssh-ai-agent.service"
LOGIN_USER="${SUDO_USER:-azureuser}"
LOGIN_GROUP="$(id -gn "$LOGIN_USER" 2>/dev/null || echo "$LOGIN_USER")"
AGENT_TMP="$(mktemp)"
STORE_TMP="$(mktemp)"
GITHUB_TMP="$(mktemp)"
trap 'rm -f -- "$AGENT_TMP" "$STORE_TMP" "$GITHUB_TMP"' EXIT
SOURCE_COMMIT="${DYSSH_AI_SOURCE_COMMIT:-unknown}"

if [[ "$(id -u)" -ne 0 ]]; then
  echo "Bu kurulum sudo ile çalıştırılmalı."
  exit 1
fi
if ! id "$LOGIN_USER" >/dev/null 2>&1; then
  echo "Kullanıcı bulunamadı: $LOGIN_USER"
  exit 1
fi
if ! command -v curl >/dev/null 2>&1; then
  apt-get update
  apt-get install -y curl
fi
if ! command -v python3 >/dev/null 2>&1; then
  apt-get update
  apt-get install -y python3
fi

echo "=== DYSSH AI Agent kurulumu ==="
install -d -m 755 "$APP_DIR"
install -d -m 750 -o "$LOGIN_USER" -g "$LOGIN_GROUP" "$DATA_DIR"
install -d -m 750 -o root -g "$LOGIN_GROUP" "$CONFIG_DIR"

echo "[1/5] Agent kaynak dosyaları hazırlanıyor..."
if [[ -n "${DYSSH_AI_SOURCE_DIR:-}" ]]; then
  SOURCE_DIR="$(realpath "$DYSSH_AI_SOURCE_DIR")"
  for file in agent.py store.py github_app.py; do
    [[ -s "$SOURCE_DIR/$file" ]] || { echo "Kaynak dosya bulunamadı: $SOURCE_DIR/$file"; exit 1; }
  done
  cp -- "$SOURCE_DIR/agent.py" "$AGENT_TMP"
  cp -- "$SOURCE_DIR/store.py" "$STORE_TMP"
  cp -- "$SOURCE_DIR/github_app.py" "$GITHUB_TMP"
  if [[ "$SOURCE_COMMIT" == "unknown" ]] && command -v git >/dev/null 2>&1; then
    SOURCE_COMMIT="$(git -C "$SOURCE_DIR/.." rev-parse HEAD 2>/dev/null || echo unknown)"
  fi
else
  curl -fsSL "$RAW/agent.py" -o "$AGENT_TMP"
  curl -fsSL "$RAW/store.py" -o "$STORE_TMP"
  curl -fsSL "$RAW/github_app.py" -o "$GITHUB_TMP"
fi
python3 - "$AGENT_TMP" "$STORE_TMP" "$GITHUB_TMP" <<'PY'
import ast, sys
from pathlib import Path
for source in sys.argv[1:]:
    ast.parse(Path(source).read_text(encoding="utf-8"), filename=source)
PY
BACKUP_SUFFIX="$(date -u +%Y%m%dT%H%M%SZ)"
for file in agent.py store.py github_app.py; do
  if [[ -f "$APP_DIR/$file" ]]; then
    cp -p "$APP_DIR/$file" "$APP_DIR/$file.backup-$BACKUP_SUFFIX"
  fi
done
install -m 755 "$AGENT_TMP" "$APP_DIR/agent.py"
install -m 644 "$STORE_TMP" "$APP_DIR/store.py"
install -m 644 "$GITHUB_TMP" "$APP_DIR/github_app.py"

echo "[Agent sürümü] Kod sürümü ve fingerprint hazırlanıyor..."
MANIFEST_DIR="/usr/local/share/dyssh-ai"
MANIFEST="$MANIFEST_DIR/manifest.json"
AGENT_VERSION="$(python3 - "$AGENT_TMP" <<'PY'
import ast, sys
tree = ast.parse(open(sys.argv[1], encoding="utf-8").read())
for node in tree.body:
    if isinstance(node, ast.Assign):
        if any(isinstance(target, ast.Name) and target.id == "AGENT_VERSION" for target in node.targets):
            print(ast.literal_eval(node.value))
            break
else:
    raise SystemExit("AGENT_VERSION is missing")
PY
)"
echo "Agent version: $AGENT_VERSION"
echo "[2/5] NVIDIA ayarları hazırlanıyor..."
SOURCE_CONFIG="/etc/ai-developer/agent.env"
NVIDIA_KEY=""
NVIDIA_MODEL="private/nvidia/nemotron-3.5-super-120b-a12b"
if [[ -f "$CONFIG_DIR/agent.env" ]] && grep -q '^NVIDIA_API_KEY=nvapi-' "$CONFIG_DIR/agent.env"; then
  CONFIG_READY=1
elif [[ -f "$SOURCE_CONFIG" ]]; then
  CONFIG_READY=0
elif [[ -f "$CONFIG_DIR/agent.env" ]]; then
  SOURCE_CONFIG="$CONFIG_DIR/agent.env"
  CONFIG_READY=0
else
  CONFIG_READY=0
fi

if [[ "$CONFIG_READY" -eq 1 ]]; then
  MODEL_FROM_SOURCE="$(python3 - "$CONFIG_DIR/agent.env" <<'PY'
import sys
from pathlib import Path
for line in Path(sys.argv[1]).read_text().splitlines():
    if line.startswith("NVIDIA_MODEL="):
        print(line.split("=", 1)[1].strip().strip('"').strip("'"))
        break
PY
)"
  [[ -n "$MODEL_FROM_SOURCE" ]] && NVIDIA_MODEL="$MODEL_FROM_SOURCE"
else
  if [[ -f "$SOURCE_CONFIG" ]]; then
    NVIDIA_KEY="$(python3 - "$SOURCE_CONFIG" <<'PY'
import sys
from pathlib import Path
for line in Path(sys.argv[1]).read_text().splitlines():
    if line.startswith("NVIDIA_API_KEY="):
        print(line.split("=", 1)[1].strip().strip('"').strip("'"))
        break
PY
)"
    MODEL_FROM_SOURCE="$(python3 - "$SOURCE_CONFIG" <<'PY'
import sys
from pathlib import Path
for line in Path(sys.argv[1]).read_text().splitlines():
    if line.startswith("NVIDIA_MODEL="):
        print(line.split("=", 1)[1].strip().strip('"').strip("'"))
        break
PY
)"
    [[ -n "$MODEL_FROM_SOURCE" ]] && NVIDIA_MODEL="$MODEL_FROM_SOURCE"
  fi

  if [[ -r /dev/tty ]]; then
    read -r -s -p "Yeni NVIDIA API key (Enter = mevcut ayarı koru): " NEW_NVIDIA_KEY </dev/tty
    echo
    if [[ -n "$NEW_NVIDIA_KEY" ]]; then NVIDIA_KEY="$NEW_NVIDIA_KEY"; fi
  fi
  if [[ -z "$NVIDIA_KEY" ]]; then
    echo "NVIDIA API anahtarı bulunamadı. Mevcut VM ayarını kontrol et; anahtar sohbete yazılmamalı."
    exit 1
  fi
  if [[ ! "$NVIDIA_KEY" =~ ^nvapi-[A-Za-z0-9_-]+$ ]]; then
    echo "NVIDIA API anahtar biçimi geçersiz. Panelden yeni anahtar oluşturup tekrar dene."
    unset NVIDIA_KEY
    exit 1
  fi

  export DYSSH_NVIDIA_KEY="$NVIDIA_KEY" DYSSH_NVIDIA_MODEL="$NVIDIA_MODEL"
  python3 - "$CONFIG_DIR/agent.env" <<'PY'
import os, sys
from pathlib import Path
p = Path(sys.argv[1])
lines = [
    "NVIDIA_API_KEY=" + os.environ["DYSSH_NVIDIA_KEY"],
    "NVIDIA_MODEL=" + os.environ["DYSSH_NVIDIA_MODEL"],
    "NVIDIA_BASE_URL=https://integrate.api.nvidia.com/v1",
]
p.write_text("\n".join(lines) + "\n", encoding="utf-8")
os.chmod(p, 0o640)
PY
  unset NVIDIA_KEY DYSSH_NVIDIA_KEY DYSSH_NVIDIA_MODEL
fi

if [[ -n "${DYSSH_GITHUB_APP_ID:-}" || -n "${DYSSH_GITHUB_APP_INSTALLATION_ID:-}" || -n "${DYSSH_GITHUB_APP_OWNER:-}" ]]; then
  if [[ ! "${DYSSH_GITHUB_APP_ID:-}" =~ ^[0-9]{1,20}$ ||
        ! "${DYSSH_GITHUB_APP_INSTALLATION_ID:-}" =~ ^[0-9]{1,20}$ ||
        ! "${DYSSH_GITHUB_APP_OWNER:-}" =~ ^[A-Za-z0-9-]{1,39}$ ]]; then
    echo "GitHub App ID, installation ID veya owner ayarı geçersiz."
    exit 1
  fi
  export DYSSH_GITHUB_APP_ID DYSSH_GITHUB_APP_INSTALLATION_ID DYSSH_GITHUB_APP_OWNER
  python3 - "$CONFIG_DIR/agent.env" <<'PY'
import os, sys
from pathlib import Path

path = Path(sys.argv[1])
updates = {
    "GITHUB_APP_ID": os.environ["DYSSH_GITHUB_APP_ID"],
    "GITHUB_APP_INSTALLATION_ID": os.environ["DYSSH_GITHUB_APP_INSTALLATION_ID"],
    "GITHUB_APP_OWNER": os.environ["DYSSH_GITHUB_APP_OWNER"].lower(),
    "GITHUB_APP_PRIVATE_KEY_PATH": "/etc/dyssh-ai/github-app.pem",
}
lines = path.read_text(encoding="utf-8").splitlines()
written = set()
result = []
for line in lines:
    key = line.split("=", 1)[0].strip() if "=" in line else ""
    if key in updates:
        if key not in written:
            result.append(f"{key}={updates[key]}")
            written.add(key)
    else:
        result.append(line)
for key, value in updates.items():
    if key not in written:
        result.append(f"{key}={value}")
path.write_text("\n".join(result) + "\n", encoding="utf-8")
os.chmod(path, 0o640)
PY
  unset DYSSH_GITHUB_APP_ID DYSSH_GITHUB_APP_INSTALLATION_ID DYSSH_GITHUB_APP_OWNER
fi

echo "[3/5] Agent yetkileri güvenli biçimde ayarlanıyor..."
# The worker runs as the SSH login user and does not modify sudoers.
chown root:"$LOGIN_GROUP" "$CONFIG_DIR/agent.env"
chmod 640 "$CONFIG_DIR/agent.env"
install -d -m 750 -o "$LOGIN_USER" -g "$LOGIN_GROUP" "$DATA_DIR/jobs" "$DATA_DIR/events"

echo "[4/5] systemd servisi kuruluyor..."
cat > "$SERVICE" <<EOF
[Unit]
Description=DYSSH Autonomous NVIDIA VM Agent
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$LOGIN_USER
Group=$LOGIN_GROUP
WorkingDirectory=/home/$LOGIN_USER
Environment=DYSSH_AI_DATA=$DATA_DIR
Environment=DYSSH_AI_DATABASE=$DATA_DIR/state.sqlite3
Environment=DYSSH_AI_CONFIG=$CONFIG_DIR/agent.env
Environment=DYSSH_AI_COMMAND_TIMEOUT=240
Environment=DYSSH_AI_MAX_CONCURRENT_TASKS=2
Environment=DYSSH_AI_COMMAND_QUEUE_TIMEOUT=30
ExecStart=/usr/bin/python3 $APP_DIR/agent.py
Restart=always
RestartSec=3
UMask=0077
NoNewPrivileges=false
PrivateTmp=true
ProtectHome=false

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable dyssh-ai-agent.service
systemctl restart dyssh-ai-agent.service

echo "[5/5] Kurulum kontrol ediliyor..."
sleep 2
if ! systemctl is-active --quiet dyssh-ai-agent.service; then
  echo "Yeni DYSSH agent sağlıklı başlamadı; önceki kod geri yükleniyor." >&2
  for file in agent.py store.py github_app.py; do
    previous="$APP_DIR/$file.backup-$BACKUP_SUFFIX"
    if [[ -f "$previous" ]]; then
      cp -p -- "$previous" "$APP_DIR/$file"
    else
      rm -f -- "$APP_DIR/$file"
    fi
  done
  systemctl daemon-reload
  systemctl restart dyssh-ai-agent.service || true
  systemctl status dyssh-ai-agent.service --no-pager || true
  journalctl -u dyssh-ai-agent.service -n 40 --no-pager || true
  echo "Kod geri alma denendi. Önceki dosya yedekleri: $APP_DIR/*.backup-$BACKUP_SUFFIX" >&2
  exit 1
fi

echo "[Sürüm kaydı] Çalışan servis doğrulandı; manifest atomik yazılıyor..."
AGENT_SHA256="$(sha256sum "$APP_DIR/agent.py" | awk '{print $1}')"
STORE_SHA256="$(sha256sum "$APP_DIR/store.py" | awk '{print $1}')"
GITHUB_SHA256="$(sha256sum "$APP_DIR/github_app.py" | awk '{print $1}')"
install -d -m 755 "$MANIFEST_DIR"
python3 - "$MANIFEST" "$AGENT_VERSION" "$REF" "$AGENT_SHA256" "$STORE_SHA256" "$GITHUB_SHA256" "$SOURCE_COMMIT" <<'PY'
import json, os, sys, tempfile, time
from pathlib import Path
path, version, source_ref, agent_sha, store_sha, github_sha, source_commit = sys.argv[1:]
target = Path(path)
payload = {
    "agent_version": version,
    "source_ref": source_ref,
    "source_commit": source_commit,
    "installed_at_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    "files": {"agent.py": agent_sha, "store.py": store_sha, "github_app.py": github_sha},
}
fd, temporary = tempfile.mkstemp(prefix="manifest.", dir=str(target.parent))
try:
    with os.fdopen(fd, "w", encoding="utf-8") as stream:
        json.dump(payload, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
        stream.flush()
        os.fsync(stream.fileno())
    os.chmod(temporary, 0o644)
    os.replace(temporary, target)
finally:
    if os.path.exists(temporary):
        os.unlink(temporary)
PY

echo
echo "DYSSH AI Agent kuruldu."
echo "Servis: $(systemctl is-active dyssh-ai-agent.service)"
echo "Çalışan kullanıcı: $LOGIN_USER"
echo "Ağ portu açılmadı; Android komutları mevcut SSH üzerinden iletiliyor."
echo "Görev dizini: $DATA_DIR/jobs"
echo "SQLite: $DATA_DIR/state.sqlite3"
echo "Model: $NVIDIA_MODEL"
echo
echo "Sohbet ve görevler SQLite veritabanında kalıcı olarak saklanıyor."
systemctl --no-pager --full status dyssh-ai-agent.service | sed -n '1,12p'
