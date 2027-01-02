// SPDX-License-Identifier: Apache-2.0
package org.tatrman.worker.postgres.connection

import io.mockk.every
import io.mockk.mockk
import org.postgresql.core.BaseConnection
import org.postgresql.jdbc.PreferQueryMode
import java.sql.Connection

/** A connection as pgjdbc gives it with the URL that the worker builds: its answers to what a question asks first. */
internal fun driverConnection(
    readOnlyHeld: Boolean = true,
    queryMode: PreferQueryMode = PreferQueryMode.EXTENDED,
): Connection =
    mockk<BaseConnection>(relaxed = true).also {
        every { it.unwrap(BaseConnection::class.java) } returns it
        every { it.hintReadOnly() } returns readOnlyHeld
        every { it.preferQueryMode } returns queryMode
        every { it.standardConformingStrings } returns true
    }
