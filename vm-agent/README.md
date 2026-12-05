# DYSSH + ZeroClaw native WebSocket

DYSSH Android now connects directly to the ZeroClaw Gateway WebSocket at `https://zeroclaw.dinceryuksek.com/ws/chat`.

- The Android app obtains a one-time ZeroClaw pairing code through the existing authenticated SSH connection.
- The pairing exchange returns a Gateway bearer token, which DYSSH stores with Android Keystore-backed encryption.
- Chat messages, streaming responses, conversation history, abort and delete use the native Gateway HTTP/WebSocket API.
- The NVIDIA NIM API key stays in the VM's ZeroClaw configuration.
- The Gateway remains on `127.0.0.1:42617`; do not open this port in the Azure NSG.

Cloudflare publishes the existing VM tunnel hostname `zeroclaw.dinceryuk.com` to `http://127.0.0.1:42617`. The existing `ssh.dinceryuk.com` route remains available for SSH and first-time pairing.

## VM migration

After installing the native-WebSocket APK and confirming that a message receives a reply, run the one-time migration from the `dincer552/zeroclawdyssh` repository:

```bash
curl -fsSL https://raw.githubusercontent.com/dincer552/zeroclawdyssh/cleanup/remove-legacy-bridge/scripts/migrate-native-websocket.sh | bash
```

This disables A2A, removes the old Python bridge and its old pairing/history state, and removes the 60-second bridge updater. It preserves the ZeroClaw service, NVIDIA configuration/API keys, memory, workspace, SQLite session history, and ops/worker prompts. No backup is created.

## Legacy DYSSH worker

The old `dyssh-ai-agent.service` and its SQLite task store are separate from the ZeroClaw Gateway. Do not remove them as part of the WebSocket migration unless you explicitly want to retire that older worker as well. The native chat path no longer depends on it.
