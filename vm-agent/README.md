# DYSSH VM Agent (optional legacy component)

This folder contains the separate legacy DYSSH VM Agent and its optional installer.
It is not required by the Android SSH client and is not part of the SSH connection,
terminal, VM status, log upload, or Azure cost screens.

The Android app no longer includes an AI chat or task panel. No ZeroClaw gateway,
daemon, bridge, model runtime, or ZeroClaw VM control script is installed by this
component.

Use install-ai-agent.sh only when intentionally deploying the separate legacy
VM Agent. It is independent of the Android SSH client. The ZeroClaw-specific
deployment and migration scripts have been retired.
