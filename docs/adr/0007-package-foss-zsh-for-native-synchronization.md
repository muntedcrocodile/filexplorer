# Package FOSS zsh for native synchronization

Status: accepted. To be replaced by [ADR-0029](0029-package-fish-atuin-and-a-small-linux.md), which is a proposal.

On 2026-11-11 packaged FOSS zsh with native integration was chosen after a review of a separate source-built candidate. The candidate had host and build results, but its Android runtime was untested. This replaces the installed Android system-shell requirement for local v1 sessions, allowing native ownership/cwd protocol integration without injecting navigation commands into terminal input. Keep app identity/platform restrictions, genuine PTY interaction, immutable installer-managed execution and exact selected source/data/notices; no Linux distribution, package manager, writable-home executable download or unrelated shell fallback is added. The decision authorizes production integration, not a claim that the candidate is a production bridge or that Android/GrapheneOS/IME/job control/lifecycle acceptance has passed.

The rebuild retained the packaged shell. [ADR-0012](0012-rebuild-the-application-layer.md) records the switch
to unmodified upstream zsh with standard hooks and a private channel for
directory synchronization. The original candidate's tests do not validate
this implementation.
