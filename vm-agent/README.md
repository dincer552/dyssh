# DYSSH autonomous VM AI agent

This is a lightweight, SSH-controlled NVIDIA Nemotron agent for the DYSSH Android app.

## VM install

The installer reuses `NVIDIA_API_KEY` and `NVIDIA_MODEL` from the existing
`/etc/ai-developer/agent.env` created by the My App Store AI Developer setup.
It does not print the key, expose an HTTP port, install a local model, or change
Azure NSG/firewall rules.

Install the VM agent from the main branch with:

```bash
curl -fsSL https://raw.githubusercontent.com/dincer552/dyssh/main/vm-agent/install-ai-agent.sh | sudo bash
```

The installer creates:

- `/opt/dyssh-ai/agent.py`: persistent job worker and NVIDIA tool-call loop.
- `/etc/dyssh-ai/agent.env`: NVIDIA credentials and model, not stored in the app.
- `/var/lib/dyssh-ai/jobs`: durable task queue and job state.
- `/var/lib/dyssh-ai/events`: event stream polled by DYSSH over authenticated SSH.
- `dyssh-ai-agent.service`: systemd worker which continues after the phone disconnects.

The agent now reports a multi-step plan and phase updates, retries transient NVIDIA HTTP and
network failures with bounded exponential backoff, compacts old conversation context while
preserving the original request and recent tool exchanges, limits oversized tool batches,
detects repeated identical mutations, and marks empty model replies as failed rather than
falsely successful. There is no AI-step ceiling; a task continues until the model completes it
or the user cancels it. Command-level timeouts and security deny rules remain active.

## Security / authority

The service listens on no network port. DYSSH submits and polls jobs through the
existing authenticated SSH connection by invoking the local CLI.

The agent runs as the configured SSH login user. The installer does not grant blanket
passwordless sudo; privileged operations only work when that account already has the required
permissions. The agent has deny rules for high-impact destructive commands, credential paths,
force-pushes, cloud resource deletion and actions likely to lock out SSH. These controls are
defense-in-depth, not a guarantee against a compromised model. Keep VM backups and grant only
the permissions you actually need.

The NVIDIA key is held on the VM and is never included in Android requests.
The user prompt, selected tool calls, command output and task event messages are
sent to NVIDIA for inference. Do not ask the agent to process confidential data
that must not leave the VM.

## Task CLI

```bash
python3 /opt/dyssh-ai/agent.py list --limit 10
python3 /opt/dyssh-ai/agent.py status --id JOB_UUID --after 0
python3 /opt/dyssh-ai/agent.py cancel --id JOB_UUID
```

## Validation

```bash
python3 -m py_compile vm-agent/agent.py vm-agent/test_agent.py
python3 -m unittest discover -s vm-agent -p 'test_*.py' -v
bash -n vm-agent/install-ai-agent.sh
```
