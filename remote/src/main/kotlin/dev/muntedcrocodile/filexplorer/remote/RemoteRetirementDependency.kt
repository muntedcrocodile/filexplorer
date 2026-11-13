package dev.muntedcrocodile.filexplorer.remote

/** Denial-only thread fact for the outer application lifecycle. False grants no
 * admission/retirement authority and never replaces actual holder/task settlement. */
fun hasRemoteRetirementDependencyOnCurrentThread():Boolean = CanonicalProducer.onThread()!=null
