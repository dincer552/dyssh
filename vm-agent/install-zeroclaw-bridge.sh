#!/usr/bin/env bash
set -Eeuo pipefail

if [[ "$(id -u)" -eq 0 ]]; then
  echo "Run this check as the ZeroClaw service user, not root." >&2
  exit 1
fi

DESTINATION="$HOME/.zeroclaw/dyssh-zeroclaw-bridge.py"
[[ -f "$DESTINATION" ]] || {
  echo "ZeroClaw bridge is not installed. Install the zeroclawdyssh release updater first." >&2
  exit 1
}
command -v python3 >/dev/null
HELP="$(python3 "$DESTINATION" --help 2>&1)"
grep -q -- "--history" <<<"$HELP" || {
  echo "The installed bridge is outdated. Wait for the latest ZeroClaw release updater." >&2
  exit 1
}
systemctl is-active --quiet zeroclaw.service || {
  echo "zeroclaw.service is not active." >&2
  exit 1
}

echo "Current ZeroClaw A2A chat bridge is installed and supports per-chat history."
echo "The bridge is managed by the zeroclawdyssh release updater."
echo "No files, services, API keys, pairing tokens or firewall settings were changed."
