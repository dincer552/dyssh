#!/usr/bin/env bash
set -Eeuo pipefail

# Retire only the separate legacy DYSSH VM Agent service.
# This does not touch ZeroClaw, SSH, Cloudflare Tunnel, or the agent's data.

if [[ "$(id -u)" -ne 0 ]]; then
  command -v sudo >/dev/null 2>&1 || { echo "sudo is required." >&2; exit 1; }
  exec sudo -- bash "$0" "$@"
fi

SERVICE="dyssh-ai-agent.service"
UNIT="/etc/systemd/system/$SERVICE"

if systemctl list-unit-files "$SERVICE" --no-legend 2>/dev/null | grep -q "$SERVICE"; then
  systemctl disable --now "$SERVICE" || true
fi
rm -f -- "$UNIT"
systemctl daemon-reload
systemctl reset-failed "$SERVICE" >/dev/null 2>&1 || true

echo "Legacy DYSSH VM Agent service unit removed (when present)."
echo "Preserved: /opt/dyssh-ai, /etc/dyssh-ai and /var/lib/dyssh-ai data."
