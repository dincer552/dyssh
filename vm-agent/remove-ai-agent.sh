#!/usr/bin/env bash
set -Eeuo pipefail

SERVICE="dyssh-ai-agent.service"
UNIT="/etc/systemd/system/$SERVICE"
TIMESTAMP="$(date -u +%Y%m%dT%H%M%SZ)"
BACKUP="/var/backups/dyssh-ai-agent/$TIMESTAMP"

[[ "$(id -u)" -ne 0 ]] || { echo "Bu betiği root değil, sudo yetkili SSH kullanıcısıyla çalıştır." >&2; exit 1; }
command -v sudo >/dev/null
command -v systemctl >/dev/null

if sudo test -f "$UNIT"; then
  sudo install -d -o root -g root -m 700 "$BACKUP"
  sudo cp -a "$UNIT" "$BACKUP/$SERVICE"
  sudo systemctl disable --now "$SERVICE"
  sudo rm -f -- "$UNIT"
  sudo systemctl daemon-reload
  sudo systemctl reset-failed "$SERVICE" >/dev/null 2>&1 || true
fi

if sudo test -e "$UNIT"; then
  echo "HATA: systemd birimi kaldırılamadı." >&2
  exit 1
fi

echo "DYSSH AI Agent servisi durduruldu ve systemd birimi kaldırıldı."
echo "Korundu: /opt/dyssh-ai, /etc/dyssh-ai, /var/lib/dyssh-ai ve görev/veritabanı verileri."
if sudo test -f "$BACKUP/$SERVICE"; then
  echo "Servis birimi yedeği: $BACKUP/$SERVICE"
fi
echo "ZeroClaw servisine ve NVIDIA ZeroClaw yapılandırmasına dokunulmadı."
