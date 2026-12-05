#!/usr/bin/env bash
set -Eeuo pipefail

REPO_DIR="${DYSSH_REPO_DIR:-$HOME/.zeroclaw/agents/ops/workspace/dyssh}"
PUBLIC_REPO="https://raw.githubusercontent.com/dincer552/zeroclawdyssh"
PUBLIC_REF="cleanup/remove-legacy-bridge"

fail(){ echo "HATA: $*" >&2; exit 1; }
[[ "$(id -u)" -ne 0 ]] || fail "Run as the DYSSH SSH user, not root."
command -v git >/dev/null || fail "git is required."
command -v sudo >/dev/null || fail "sudo is required."
[[ -d "$REPO_DIR/.git" ]] || fail "DYSSH Git checkout not found: $REPO_DIR"
[[ -z "$(git -C "$REPO_DIR" status --porcelain)" ]] || fail "DYSSH checkout is not clean."

echo "[1/3] Retired A2A bridge and updater are being removed..."
curl -fsSL "$PUBLIC_REPO/$PUBLIC_REF/scripts/migrate-native-websocket.sh" | bash

echo "[2/3] Installing ZeroClaw status/restart control..."
curl -fsSL "$PUBLIC_REPO/main/scripts/install-agent-controls.sh" | bash

echo "[3/3] Verifying ZeroClaw..."
/usr/bin/python3 /usr/local/libexec/dyssh-zeroclaw-agent-control.py status | python3 -m json.tool
systemctl is-active --quiet zeroclaw.service || fail "zeroclaw.service is not active."

echo
echo "Native ZeroClaw WebSocket VM migration completed."
echo "The old dyssh-ai-agent.service was not modified."
