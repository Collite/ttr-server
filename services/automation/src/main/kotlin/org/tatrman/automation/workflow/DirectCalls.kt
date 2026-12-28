// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.identity.Caller
import java.time.Duration
import javax.sql.DataSource

/** The calls that belong to no workflow, as the routes see them. */
interface DirectRuns {
    /** Performs one modeled operation. */
    fun call(
        caller: Caller,
        operation: String,
        body: String,
    ): RunView

    /** Calls a procedure that no model names. */
    fun raw(
        caller: Caller,
        body: String,
    ): RunView

    /** [run] once it has ended, or as it is when the time for waiting is over. */
    suspend fun ended(run: RunView): RunView
}

/** Admission of the direct calls: each is a run of one step, on a process that the service brings itself. */
class DirectCalls(
    private val served: () -> Bundle?,
    private val performers: Performers,
    private val engine: WorkflowEngine,
    private val db: DataSource,
    private val deadline: Duration,
    /** The release of this service. */
    private val version: String = "dev",
) : DirectRuns {
    override fun call(
        caller: Caller,
        operation: String,
        body: String,
    ): RunView = TODO()

    override fun raw(
        caller: Caller,
        body: String,
    ): RunView = TODO()

    override suspend fun ended(run: RunView): RunView = TODO()
}
