#!/usr/bin/env bash
set -Eeuo pipefail

SERVICE="dyssh-ai-agent.service"
UNIT="/etc/systemd/system/$SERVICE"

[[ "$(id -u)" -ne 0 ]] || { echo "Run as the sudo-enabled SSH user, not root." >&2; exit 1; }
command -v sudo >/dev/null
command -v systemctl >/dev/null
systemctl is-active --quiet zeroclaw.service || { echo "zeroclaw.service must be active." >&2; exit 1; }

python3 - <<'PY'
import socket
with socket.create_connection(("127.0.0.1", 42617), timeout=3):
    pass
print("Native ZeroClaw Gateway is reachable on loopback.")
PY

if sudo test -f "$UNIT"; then
  sudo systemctl disable --now "$SERVICE"
  sudo rm -f -- "$UNIT"
  sudo systemctl daemon-reload
  sudo systemctl reset-failed "$SERVICE" >/dev/null 2>&1 || true
fi

if sudo test -e "$UNIT"; then
  echo "ERROR: systemd unit could not be removed." >&2
  exit 1
fi

echo "Legacy DYSSH AI Agent service stopped and its systemd unit removed."
echo "Preserved: /opt/dyssh-ai, /etc/dyssh-ai, /var/lib/dyssh-ai and task/database data."
echo "No backup was created. ZeroClaw and NVIDIA configuration were not changed."
