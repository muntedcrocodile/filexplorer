package dev.muntedcrocodile.filexplorer.core

/** Opaque process-local subject, never serialized/reconstructed from metadata. Merely
 * implementing/copying this interface grants nothing: the actual issuer must validate
 * concrete live gate/member/producer/output/scope membership before opening content.
 * Borrowed archive-output admission is distinct from a managed-job consumer claim. */
interface PrivateReadAdmission
