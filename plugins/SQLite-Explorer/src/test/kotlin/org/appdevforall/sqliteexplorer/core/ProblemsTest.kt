package org.appdevforall.sqliteexplorer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class ProblemsTest {
    @Test
    fun `connection problems offer to reconnect, SQL errors keep the server's message`() {
        assertTrue(Problems.describe(UnreachableException("x")).reconnect)
        assertTrue(Problems.describe(TokenRejectedException()).reconnect)
        assertTrue(Problems.describe(SocketTimeoutException()).reconnect)

        val sql = Problems.describe(ToolException("no such table: x", null))
        assertEquals("no such table: x", sql.message)
        assertFalse(sql.reconnect)

        val old = Problems.describe(UnsupportedServerException("no column types"))
        assertTrue(old.message.contains("newer Code on the Go"))
        assertFalse(old.reconnect)

        assertFalse(Problems.describe(SecurityException()).reconnect)

        val disabled = Problems.describe(IllegalStateException("SQLite Explorer is disabled."))
        assertEquals("SQLite Explorer is disabled.", disabled.message)
        assertFalse(disabled.reconnect)
    }

    @Test
    fun `a refused write and a missing app function say why`() {
        val write = Problems.describe(ToolException("not authorized", null)).message
        assertTrue(write.startsWith("not authorized"))
        assertTrue(write.endsWith(Problems.READ_ONLY_HINT))

        val function = Problems.describe(ToolException("no such function: slugify", null)).message
        assertTrue(function.startsWith("no such function: slugify"))
        assertTrue(function.endsWith(Problems.APP_FUNCTION_HINT))

        // The integrity checks' wording for the same cause.
        val integrity = Problems.describe(ToolException("unknown function: slugify()", null)).message
        assertTrue(integrity.startsWith("unknown function: slugify()"))
        assertTrue(integrity.endsWith(Problems.INTEGRITY_APP_FUNCTION_HINT))
        assertTrue(integrity.contains(Problems.APP_FUNCTION_HINT))

        assertEquals("near \"SELEC\": syntax error", Problems.describe(ToolException("near \"SELEC\": syntax error", null)).message)
    }
}
