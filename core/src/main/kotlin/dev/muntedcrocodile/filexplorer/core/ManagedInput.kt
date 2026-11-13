package dev.muntedcrocodile.filexplorer.core

/** Durable lookup only. Copying this value, a Location, request or digest grants neither
 * consumer admission nor private read/disposition authority. */
@JvmInline value class ManagedInputRef(val value: String) {
    init { require(value.length in 1..128 && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }) }
}

/** Process-local issuer capability. Implementing this marker is not authority: the actual
 * job/catalog issuer must resolve the SAME object in its private identity registry. */
interface ManagedInputAdmission
