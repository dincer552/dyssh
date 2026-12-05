# DYSSH AI agent geçişi

DYSSH Android sohbeti ZeroClaw `ops` agent'ına bağlanır. Mesajlar Android uygulamasının mevcut, doğrulanmış SSH/Cloudflare Access bağlantısından VM'deki ZeroClaw köprüsüne iletilir; NVIDIA API anahtarı VM'de kalır. Android'e anahtar veya ZeroClaw gateway token'ı gönderilmez.

Güncel VM kurulumunda `zeroclaw.service` tek AI çalışma servisidir. Android sohbeti yanıtları için `dyssh-ai-agent.service` veya NVIDIA NIM worker çalıştırılmaz. ZeroClaw köprüsü `dincer552/zeroclawdyssh` release paketiyle `~/.zeroclaw/dyssh-zeroclaw-bridge.py` yoluna kurulur ve VM updater tarafından güncellenir.

## Eski DYSSH worker

`agent.py`, `store.py`, `github_app.py`, SQLite sohbet/görev veritabanı ve `dyssh-ai-agent.service` eski, artık kullanılmayan mimaridir. `install-ai-agent.sh` yalnızca geri dönüş/inceleme için tutulur; normal dağıtım akışı tarafından çağrılmaz.

Kaldırma betiği systemd servisini durdurup birim dosyasını kaldırır. Geri dönüş için birim dosyasının yedeğini `/var/backups/dyssh-ai-agent/` altında tutar. Aşağıdaki eski dosyaları ve verileri silmez:

- `/opt/dyssh-ai/`
- `/etc/dyssh-ai/` (NVIDIA anahtarı dahil)
- `/var/lib/dyssh-ai/` (SQLite sohbet, görev ve checkpoint verileri)
- eski JSON görev dosyaları

Eski SQLite geçmişi arşiv olarak korunur; mevcut görev ve sohbet kayıtları yeni ZeroClaw sohbet listesine otomatik taşınmaz. Yeni Android sürümünün ZeroClaw üzerinden yanıt verdiği doğrulandıktan sonra, VM’de şu komutla eski servisi kapatıp kaldır:

```bash
bash ~/.zeroclaw/agents/ops/workspace/dyssh/vm-agent/remove-ai-agent.sh
```

Mevcut checkout yolu farklıysa betiği DYSSH deposundaki `vm-agent/remove-ai-agent.sh` dosyasından çalıştır. Normal dağıtım betiği (`deploy-azure-vm.sh`) bu kaldırmayı da uygular.

## ZeroClaw köprüsü

Köprü yalnızca loopback'teki ZeroClaw A2A servisine bağlanır. Eşleştirme token'ı ve her sohbetin son mesajları VM'de sahibi dışına kapalı izinlerle saklanır. Sohbet geçmişleri ayrı tutulur. Android sadece kullanıcı mesajını ve sohbet kimliğini mevcut SSH oturumundan gönderir; NVIDIA anahtarı hiçbir zaman telefona taşınmaz.

ZeroClaw A2A `SendMessage` senkron çalışır. Android istekleri tamamlanana kadar açık SSH kanalında bekler; eski kalıcı görev kuyruğu, görev iptali/checkpoint devam ettirme akışı bu sohbet yolunda yoktur. Uzun veya yan etkili işlemler için ZeroClaw `ops` risk profili ve onay kontrolleri geçerlidir.

## Eski worker kurulumu

Aşağıdaki kurulum yalnızca eski NVIDIA worker'ı geri yüklemek için saklanmıştır. Güncel dağıtımda çalıştırma:

```bash
DYSSH_AI_REF="<commit-sha>"
curl -fsSL "https://raw.githubusercontent.com/dincer552/dyssh/${DYSSH_AI_REF}/vm-agent/install-ai-agent.sh" \
  | sudo env DYSSH_AI_REF="${DYSSH_AI_REF}" bash
```
