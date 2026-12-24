#!/usr/bin/env bash
set -Eeuo pipefail

# Remove only the retired ZeroClaw runtime and its private working data.
# The shared Cloudflare Tunnel, SSH services, GitHub runners, and other agents
# are intentionally preserved.

if [[ "$(id -u)" -ne 0 ]]; then
  command -v sudo >/dev/null 2>&1 || { echo "sudo is required." >&2; exit 1; }
  exec sudo -- bash "$0" "$@"
fi

TARGET_USER="${SUDO_USER:-azureuser}"
TARGET_HOME="$(getent passwd "$TARGET_USER" | cut -d: -f6)"
[[ -n "$TARGET_HOME" && "$TARGET_HOME" == /home/* ]] || {
  echo "Refusing to infer a non-standard user home for $TARGET_USER." >&2
  exit 1
}

SERVICE="zeroclaw.service"
UNIT="/etc/systemd/system/$SERVICE"

if systemctl list-unit-files "$SERVICE" --no-legend 2>/dev/null | grep -q "$SERVICE"; then
  systemctl disable --now "$SERVICE" || true
fi
rm -f -- "$UNIT"
rm -rf -- "/etc/systemd/system/$SERVICE.d"
rm -rf -- /etc/zeroclaw /var/lib/zeroclaw /var/log/zeroclaw /var/cache/zeroclaw
systemctl daemon-reload
systemctl reset-failed "$SERVICE" >/dev/null 2>&1 || true

# Remove the exact Cargo-installed executable; do not touch Cargo itself.
if [[ -x "$TARGET_HOME/.cargo/bin/cargo" ]]; then
  runuser -u "$TARGET_USER" -- "$TARGET_HOME/.cargo/bin/cargo" uninstall zeroclaw >/dev/null 2>&1 || true
fi
rm -f -- "$TARGET_HOME/.cargo/bin/zeroclaw"

# Remove the ZeroClaw data/config/workspace and dated backups only.
rm -rf -- "$TARGET_HOME/.zeroclaw"
for path in "$TARGET_HOME"/zeroclaw-backup-20261204-*; do
  [[ -e "$path" ]] && rm -rf -- "$path"
done
rm -rf -- "$TARGET_HOME/zeroclawdyssh-deploy"

# Remove ZeroClaw-only host integration, if present.
rm -f -- /usr/local/libexec/dyssh-zeroclaw-agent-control.py
rm -f -- /usr/local/bin/dyssh-zeroclaw-agent-control
rm -rf -- /usr/local/share/zeroclaw /usr/local/lib/zeroclaw

systemctl daemon-reload

if systemctl is-active --quiet "$SERVICE"; then
  echo "ERROR: $SERVICE is still active." >&2
  exit 1
fi
if [[ -e "$UNIT" || -e "$TARGET_HOME/.zeroclaw" || -e "$TARGET_HOME/.cargo/bin/zeroclaw" ]]; then
  echo "ERROR: ZeroClaw files remain; inspect manually." >&2
  exit 1
fi

echo "ZeroClaw service, executable, configuration, workspace and dated backups removed."
echo "Preserved: cloudflared/Cloudflare Access, SSH, VM status/log services, other agents, GitHub runners and app data."
