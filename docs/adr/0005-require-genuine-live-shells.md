# Require genuine live shells and disable unavailable terminals

Status: accepted.

The selected Wrap UI uses a live terminal emulator attached to a real local PTY or an interactive SSH shell with a requested remote PTY. User keystrokes go directly to the shell or foreground program, while automatic explorer directory requests still wait for acknowledged safe shell boundaries. When the selected backend cannot provide a real shell in the same filesystem context, Terminal is greyed out and disabled; the user explicitly rejected the previously approved backend command mode. This supersedes ADR-0003's fallback while retaining its shared-location and safe-navigation guarantees. Genuine shell availability does not add root privileges, a Linux distribution, or a package manager. The local shell selection was subsequently changed by explicit user choice in [ADR-0007](0007-package-foss-zsh-for-native-synchronization.md).
