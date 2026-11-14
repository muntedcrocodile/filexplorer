package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.storage.*

/** Concrete native journal/member continuity. Construction supplies no catalog claim or
 * whole-App graph seal; only the original engine's private post-commit path opens it. */
class ManagedInputFactory internal constructor(private val journal: OwnedFileJobJournal,
    private val member: PrivateIoMember, private val context: LocalStrictEvidenceContext,
    private val retainSession: (ManagedContentCatalogSession) -> Unit = {},
    private val onSessionReady: (ManagedContentCatalogSession) -> Unit = {},
    private val onInputRetired:(ManagedInputRetirement)->Unit={},
    internal val treeNamespace:PrivateArchiveTreeNamespace?=null,
    private val retainTreeSession:(ManagedTreeCatalogSession)->Unit={},
    private val onTreeRetired:suspend (ManagedTreeRetirement)->Unit={},
    private val onIncompleteTreeRetired:suspend(ManagedIncompleteTreeRetirement)->Unit={}) {
    /** Pure concrete namespace selection before original engine opening; no source or
     * consumer authority is created by selecting a factory. Existing factory is unchanged. */
    fun withTrees(namespace:PrivateArchiveTreeNamespace,retainSession:(ManagedTreeCatalogSession)->Unit={},
        onTreeRetired:suspend (ManagedTreeRetirement)->Unit={},
        onIncompleteTreeRetired:suspend(ManagedIncompleteTreeRetirement)->Unit={}):ManagedInputFactory {
        check(treeNamespace==null)
        return ManagedInputFactory(journal,member,context,retainSession=this.retainSession,onSessionReady=onSessionReady,
            onInputRetired=onInputRetired,treeNamespace=namespace,retainTreeSession=retainSession,onTreeRetired=onTreeRetired,onIncompleteTreeRetired=onIncompleteTreeRetired)
    }
    internal suspend fun incompleteTreeRetired(actual:ManagedIncompleteTreeRetirement)=onIncompleteTreeRetired(actual)
    internal suspend fun treeRetired(actual:ManagedTreeRetirement)=onTreeRetired(actual)
    internal fun openTrees(actualManaged:ManagedContentCatalogSession,actualCatalog:Any,
        retain:(ManagedTreeCatalogSession)->Unit):ManagedTreeCatalogSession =
        ManagedTreeCatalogSession.open(actualManaged,actualCatalog,checkNotNull(treeNamespace)){actual->
            retain(actual);retainTreeSession(actual)
        }
    internal fun inputRetired(actual:ManagedInputRetirement)=onInputRetired(actual)
    internal fun belongsTo(actual: OwnedFileJobJournal) = actual === journal
    internal fun requireJournal(actual: JobJournal) {
        require(when (actual) {
            is OwnedFileJobJournal -> actual === journal && actual.acceptsManagedInputFactory(this)
            is OwnedJobJournal -> actual.matchesManaged(this)
            else -> false
        }) { "Managed inputs require the original concrete native journal" }
    }
    internal fun open(actualCatalog: Any, retain: (ManagedContentCatalogSession) -> Unit): ManagedContentCatalogSession {
        var original: ManagedContentCatalogSession? = null
        val opened = ManagedContentCatalogSession.open(member, journal.binding, journal, actualCatalog, context) { actual ->
            original = actual
            retain(actual) // Actual controller owns it before trusted App routing callback can fail.
            retainSession(actual)
        }
        check(opened === original)
        onSessionReady(opened) // Native validation complete; actual owner still captured before IO.
        return opened
    }
}
