The editor DiskBackend is a test-only copy of the project's existing real-disk jobs
fixture. It uses actual isolated file bytes/stat/links/fsync for contracts through
BackendFileWorkspace. It is not shipped and does not prove Android Os or protocol
behavior. Fault hooks model failures, interrupted reads and lost job replies, never
successful file writes without effects. Tests use real reopened FileDraftStore and
FileJobJournal; no in-memory store substitutes for recovery persistence.
