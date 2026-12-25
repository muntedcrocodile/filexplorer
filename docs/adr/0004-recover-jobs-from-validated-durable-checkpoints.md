# Recover jobs from validated durable checkpoints

Status: accepted; partly implemented. An interrupted copy restarts its unfinished
item or reports it as failed, but never resumes at an offset. Terminal history and
transcripts are not saved.

Jobs use durable per-item checkpoints and phase journals, preserving completed work and paused state across interruptions. Recovery revalidates objects and partial bytes, resumes at verified offsets when the backend supports it, and otherwise restarts only unfinished items; changed objects, conflicts, and ambiguous publish/delete outcomes require intervention. This replaces the earlier proposal to report interruption and require manual retries only. Terminal recovery separately reattaches surviving sessions or reconstructs context without replaying arbitrary commands, with optional server-side tmux for remote process persistence and opt-in encrypted history/transcripts.
