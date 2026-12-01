# DYSSH autonomous VM AI agent

This is a lightweight, SSH-controlled NVIDIA Nemotron agent for the DYSSH Android app.

## VM install

The installer reuses `NVIDIA_API_KEY` and `NVIDIA_MODEL` from the existing
`/etc/ai-developer/agent.env` created by the My App Store AI Developer setup.
It does not print the key, expose an HTTP port, install a local model, or change
Azure NSG/firewall rules.

After this branch is reviewed and the Android build is ready, install with:

```bash
curl -fsSL https://raw.githubusercontent.com/dincer552/dyssh/feature/autonomous-vm-ai-agent/vm-agent/install-ai-agent.sh | sudo bash
```

The installer creates:

- `/opt/dyssh-ai/agent.py`: persistent job worker and NVIDIA tool-call loop.
- `/etc/dyssh-ai/agent.env`: NVIDIA credentials and model, not stored in the app.
- `/var/lib/dyssh-ai/jobs`: durable task queue and job state.
- `/var/lib/dyssh-ai/events`: event stream polled by DYSSH over authenticated SSH.
- `dyssh-ai-agent.service`: systemd worker which continues after the phone disconnects.

## Security / authority

The service listens on no network port. DYSSH submits and polls jobs through the
existing authenticated SSH connection by invoking the local CLI.

For unattended VM administration, the installer grants the configured SSH login
user passwordless sudo. This is effectively root authority. The agent can install
packages, manage services, edit files, run builds/tests and use Git. The agent
includes deny rules for disk formatting, wiping, root-level recursive deletion,
private-key/credential paths, and actions likely to lock out SSH. These are
defense-in-depth controls, not a substitute for VM backups or a security boundary
against a compromised model. Only install on a VM you own and trust.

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
python3 -m py_compile vm-agent/agent.py
python3 -m unittest discover -s vm-agent -p 'test_*.py' -v
bash -n vm-agent/install-ai-agent.sh
```
