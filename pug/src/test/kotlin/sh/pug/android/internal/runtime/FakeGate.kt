package sh.pug.android.internal.runtime

import kotlinx.coroutines.CompletableDeferred
import sh.pug.android.internal.protocol.Gate

/**
 * A gate the test opens and closes, recording what it is asked. After [holdRechecks], a recheck waits
 * until [releaseRechecks] or [destroy], which opens the window between a re-ask and its answer.
 */
internal class FakeGate(var open: Boolean = true) : Gate {
    /** The package of every allows() call, in order. */
    val asked = mutableListOf<String>()

    var rechecks = 0
        private set

    /** When set, every recheck that settles sets [open] to it. */
    var openAfterRecheck: Boolean? = null

    private var held: CompletableDeferred<Unit>? = null

    override fun allows(pkg: String): Boolean {
        asked += pkg
        return open
    }

    override suspend fun recheck() {
        rechecks++
        held?.await()
        openAfterRecheck?.let { open = it }
    }

    fun holdRechecks() {
        held = CompletableDeferred()
    }

    fun releaseRechecks() {
        held?.complete(Unit)
        held = null
    }

    /** As Hello.destroy(): a recheck waiting returns with no answer, and from here on nothing runs. */
    fun destroy() {
        openAfterRecheck = null
        open = false
        releaseRechecks()
    }
}
