package io.pgdescribe.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WildcardProjectionTest {
    @Test
    fun `finds wildcard targets in select and returning lists`() {
        for (sql in listOf(
            "SELECT * FROM t",
            "SELECT t.a, t./* comment */* FROM t",
            "SELECT ALL * FROM t",
            "SELECT DISTINCT ON (lower(name), id) * FROM t",
            "WITH cte AS (SELECT t.* FROM t) SELECT id FROM cte",
            "SELECT \"a.b\".* FROM t AS \"a.b\"",
            "SELECT \"a\"\"b\".* FROM t AS \"a\"\"b\"",
            "SELECT (t.row_value).* FROM t",
            "SELECT ((t.*)) FROM t",
            "DELETE FROM t RETURNING t.*",
            "(SELECT * FROM t) UNION ALL SELECT id FROM t",
        )) {
            assertEquals(sql.lastIndexOf('*'), WildcardProjection.firstOffset(sql), sql)
        }
    }

    @Test
    fun `ignores stars inside aggregate arguments and quoted text or used as operators`() {
        for (sql in listOf(
            "SELECT count(*), count(t.*), 2 * 3 FROM t",
            "SELECT t.* IS NULL FROM t",
            "SELECT (t.*) IS NULL FROM t",
            "SELECT ROW(1) = t.* FROM t",
            "SELECT (ROW(1)) = t.* FROM t",
            "SELECT id FROM t WHERE id * 2 = 4",
            "SELECT 'SELECT *', \$\$RETURNING *\$\$, \"select *\" FROM t",
            "SELECT 1 /* SELECT * FROM t */",
            "SELECT 1 -- SELECT * FROM t",
        )) {
            assertNull(WildcardProjection.firstOffset(sql), sql)
        }
    }
}
