---
status: superseded by ADR-0005
---

# Synchronize a shared tab location across shell capabilities

Each tab owns both explorer and terminal views of one shared location. Local directories use the Android shell; SFTP may use a separately authorized SSH shell with verified path mapping. Other backends use an explicitly identified backend command mode rather than fabricated shell access or mount paths. Explorer navigation is applied only at acknowledged safe shell boundaries, keeping both views at their previous confirmed location while a request is pending, so synchronization cannot inject input into unrelated programs or silently interrupt running commands.
