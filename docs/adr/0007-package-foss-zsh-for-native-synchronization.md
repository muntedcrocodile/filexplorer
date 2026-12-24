# Package FOSS zsh for native synchronization

Status: accepted.

On 2026-11-11 the user explicitly selected “Use packaged FOSS zsh with native integration” after reviewing the separate source-built candidate's host/build evidence and its untested Android runtime status. This replaces the installed Android system-shell requirement for local v1 sessions, allowing native ownership/cwd protocol integration without injecting navigation commands into terminal input. Keep app identity/platform restrictions, genuine PTY interaction, immutable installer-managed execution and exact selected source/data/notices; no Linux distribution, package manager, writable-home executable download or unrelated shell fallback is added. The decision authorizes production integration, not a claim that the candidate actor is a production bridge or that Android/GrapheneOS/IME/job control/lifecycle acceptance has passed.

The rebuild retained the packaged shell. [ADR-0012](0012-rebuild-the-application-layer.md) records the switch
to unmodified upstream zsh with standard hooks and a private channel for
directory synchronization. The original candidate's tests do not validate
this implementation.
