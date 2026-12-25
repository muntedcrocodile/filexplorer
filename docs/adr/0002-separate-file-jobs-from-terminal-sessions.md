# Separate inspectable file jobs from terminal sessions

Status: accepted.

FileXplorer includes both queued file operations with explicit conflict/cancellation/partial-failure behavior and interactive Android/SSH terminals. Cross-backend moves verify completed copying before source deletion, while completed job items need not be rolled back. The embedded terminal runs in the app's local security context or an authenticated remote SSH context; a document URI or remote URL is not a local working directory. A full Linux distribution/package manager is deferred, keeping terminal functionality compatible with the accepted unrooted, current-Android baseline.
