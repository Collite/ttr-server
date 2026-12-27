// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

/**
 * A door for specs with a target behind it. It keeps every send, and answers as its script says: one entry for each send,
 * the last one for all that follow. The target is idempotent on [key], the argument that carries the write's identifier:
 * a second call with the same one gets the first outcome and changes nothing.
 *
 * One door serves all the replicas of a spec.
 */
class StandInDoor(
    private val key: String? = null,
) : Door {
    /** What a send meets. */
    sealed interface Meets {
        /** [outcome], and the caller gets it. For a [CallOutcome.Returned] the target has done its work. */
        data class Answer(
            val outcome: CallOutcome,
        ) : Meets

        /** The target does its work with [outcome], and the answer is lost on the way back. */
        data class LostAnswer(
            val outcome: CallOutcome.Returned,
        ) : Meets
    }

    data class Send(
        val call: DoorCall,
        val key: String?,
    )

    private val script = ArrayDeque<Meets>()
    private val taken = mutableListOf<Send>()
    private val outcomes = mutableMapOf<String, CallOutcome.Returned>()
    private var work = 0

    /** Runs for each send, after it is taken and before it is answered: here a spec can hold it, or stop its replica. */
    @Volatile
    var onSend: suspend (Send) -> Unit = {}

    val sends: List<Send> get() = synchronized(this) { taken.toList() }

    /** How often the target has done its work. */
    val changes: Int get() = synchronized(this) { work }

    fun script(vararg meets: Meets) =
        synchronized(this) {
            script.clear()
            script.addAll(meets)
        }

    override suspend fun read(read: DoorRead): ReadResult = error("this door has no read path")

    override suspend fun call(call: DoorCall): CallOutcome {
        val identifier = call.args.firstOrNull { it.name == key }
        val send = Send(call, identifier?.value?.toString())
        val answer =
            synchronized(this) {
                taken += send
                val meets = checkNotNull(script.firstOrNull()) { "the stand-in door has no script" }
                if (script.size > 1) script.removeFirst()
                when (meets) {
                    is Meets.Answer -> (meets.outcome as? CallOutcome.Returned)?.let { work(send, it) } ?: meets.outcome
                    is Meets.LostAnswer -> {
                        work(send, meets.outcome)
                        CallOutcome.NoAnswer("the answer was lost")
                    }
                }
            }
        onSend(send)
        return answer
    }

    /** A call that is only checked changes nothing. */
    private fun work(
        send: Send,
        outcome: CallOutcome.Returned,
    ): CallOutcome.Returned {
        if (send.call.checkOnly) return outcome
        send.key?.let { outcomes[it] }?.let { return it }
        work++
        send.key?.let { outcomes[it] = outcome }
        return outcome
    }
}
