#!/usr/bin/env bash
set -Eeuo pipefail

# Run as the DYSSH SSH login user (normally azureuser), never as root.
REPO_DIR="${DYSSH_REPO_DIR:-$HOME/.zeroclaw/agents/ops/workspace/dyssh}"
PUBLIC_REPO="https://github.com/dincer552/zeroclawdyssh"
PUBLIC_REF="main"
AGENT_SERVICE="dyssh-ai-agent.service"

fail() { echo "HATA: $*" >&2; exit 1; }

[[ "$(id -u)" -ne 0 ]] || fail "Bu betiği root olarak değil, DYSSH SSH kullanıcısıyla çalıştır."
command -v git >/dev/null 2>&1 || fail "git bulunamadı."
command -v python3 >/dev/null 2>&1 || fail "python3 bulunamadı."
command -v sudo >/dev/null 2>&1 || fail "sudo bulunamadı."
[[ -d "$REPO_DIR/.git" ]] || fail "DYSSH Git checkout bulunamadı: $REPO_DIR"
[[ "$(git -C "$REPO_DIR" branch --show-current)" == "main" ]] || fail "Mevcut checkout main branch değil; otomatik branch değiştirmiyorum."
[[ -z "$(git -C "$REPO_DIR" status --porcelain)" ]] || fail "DYSSH checkout temiz değil. Yerel değişiklikleri korumak için dağıtımı durdurdum."

echo "[1/6] DYSSH main güncelleniyor..."
git -C "$REPO_DIR" fetch origin main
git -C "$REPO_DIR" pull --ff-only origin main
SOURCE_COMMIT="$(git -C "$REPO_DIR" rev-parse HEAD)"
echo "DYSSH source commit: $SOURCE_COMMIT"

echo "[2/6] VM agent kodu test ediliyor..."
python3 -m py_compile \
  "$REPO_DIR/vm-agent/agent.py" \
  "$REPO_DIR/vm-agent/store.py" \
  "$REPO_DIR/vm-agent/github_app.py"
python3 -m unittest discover -s "$REPO_DIR/vm-agent" -p 'test_*.py' -v
bash -n "$REPO_DIR/vm-agent/install-ai-agent.sh"

echo "[3/6] DYSSH AI Agent güncelleniyor..."
sudo env \
  DYSSH_AI_SOURCE_DIR="$REPO_DIR/vm-agent" \
  DYSSH_AI_SOURCE_COMMIT="$SOURCE_COMMIT" \
  bash "$REPO_DIR/vm-agent/install-ai-agent.sh"
systemctl is-active --quiet "$AGENT_SERVICE" || fail "$AGENT_SERVICE aktif değil; dağıtım doğrulanamadı."

echo "[4/6] ZeroClaw 0.9.0 görev orkestrasyonu uygulanıyor..."
curl -fsSL "$PUBLIC_REPO/$PUBLIC_REF/scripts/apply-task-orchestration.sh" | bash

echo "[5/6] DYSSH ve ZeroClaw sürüm/yeniden başlatma kontrolü kuruluyor..."
curl -fsSL "$PUBLIC_REPO/$PUBLIC_REF/scripts/install-agent-controls.sh" | bash

echo "[6/6] Son durum doğrulanıyor..."
/usr/bin/python3 /usr/local/libexec/dyssh-zeroclaw-agent-control.py status | python3 -m json.tool

echo
echo "Dağıtım adımları tamamlandı."
echo "DYSSH source commit: $SOURCE_COMMIT"
echo "DYSSH agent service: $(systemctl is-active "$AGENT_SERVICE")"
echo "ZeroClaw service: $(systemctl is-active zeroclaw.service)"
echo "Not: Görevler SQLite checkpoint'lerinden kurtarılır; canlı VM testini ve uygulama bağlantısını ayrıca doğrula."
