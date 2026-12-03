#!/usr/bin/env bash
set -Eeuo pipefail

REPO="dincer552/dyssh"
BRANCH="main"
DESTINATION="${HOME}/.zeroclaw/dyssh-zeroclaw-bridge.py"
TEMP_FILE="${DESTINATION}.tmp"
trap 'rm -f -- "$TEMP_FILE"' EXIT

if [[ "$(id -u)" -eq 0 ]]; then
  echo "Run this installer as the ZeroClaw service user, not root."
  exit 1
fi

ZEROCLAW="${HOME}/zeroclaw-migration/extracted/zeroclaw"
if [[ ! -x "$ZEROCLAW" ]]; then
  echo "ZeroClaw binary not found at ${ZEROCLAW}."
  exit 1
fi
if ! systemctl is-active --quiet zeroclaw.service; then
  echo "zeroclaw.service must be active before installing the bridge."
  exit 1
fi
command -v curl >/dev/null
command -v python3 >/dev/null

install -d -m 700 "${HOME}/.zeroclaw"
curl -fsSL "https://raw.githubusercontent.com/${REPO}/${BRANCH}/vm-agent/zeroclaw_bridge.py" -o "$TEMP_FILE"
python3 -m py_compile "$TEMP_FILE"
install -m 700 "$TEMP_FILE" "$DESTINATION"

echo "Installed ${DESTINATION}."
echo "No ZeroClaw services, API keys, firewall rules, or legacy DYSSH AI files were changed."
