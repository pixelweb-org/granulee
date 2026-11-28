package io.granulee.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QueryPartsTest {
    private val joined = """
        SELECT a.d.1 AS hex, b.type_readable
        FROM (
          SELECT max(ts) AS t, argMax((hex, flight), ts) AS d
          FROM flights.positions
          WHERE ts >= toDateTime('2026-11-28 09:00:00') AND note != 'a) FROM x' AND mil = 0
          GROUP BY hex
          ORDER BY t DESC
        ) a
        LEFT JOIN (SELECT hex, any(type_readable) AS type_readable FROM flights.aircraft GROUP BY hex) AS b ON b.hex = upper(a.d.1)
        LIMIT 100
    """.trimIndent()

    @Test
    fun `a query is cut into its subqueries and their clauses, in the order they are written`() {
        val parts = QueryParts.of(joined)
        assertEquals(
            listOf("query Full query", "subquery a", "filter WHERE", "group GROUP BY", "subquery b", "group GROUP BY", "join LEFT JOIN ( … ) AS b"),
            parts.map { "${it.kind} ${it.title}" },
        )
        assertEquals(listOf(0, 1, 2, 2, 1, 2, 1), parts.map { it.level })
        val a = parts[1]
        assertTrue(a.sql.startsWith("SELECT max(ts)") && a.sql.endsWith("ORDER BY t DESC"), a.sql)
        assertEquals("reads flights.positions", a.note)
        assertEquals("reads flights.aircraft, joined", parts[4].note)
        // A bracket or a keyword inside a string is text, not structure.
        assertTrue("note != 'a) FROM x'" in parts[2].sql && parts[2].sql.endsWith("mil = 0"), parts[2].sql)
        assertEquals("ON b.hex = upper(a.d.1)", parts[6].note)
        // Only what is a query by itself can be run by itself.
        assertEquals(listOf(true, true, false, false, true, false, false), parts.map { it.runnable })
        assertEquals(parts.map { it.key }.distinct(), parts.map { it.key })
    }

    @Test
    fun `subqueries in WITH and IN are found, and a UNION is not cut into clauses`() {
        val parts = QueryParts.of("WITH recent AS (SELECT id FROM t WHERE d > 1) SELECT count() FROM u WHERE id IN (SELECT id FROM recent) -- done")
        assertEquals(listOf("Full query", "recent", "WHERE", "WHERE", "Subquery 2", ), parts.map { it.title })
        assertEquals("reads t, named in WITH", parts[1].note)
        assertEquals("reads recent, inside IN ( … )", parts[4].note)
        assertEquals("id IN ( … )", parts[3].note)

        val union = QueryParts.of("SELECT a FROM x WHERE a = 1 UNION ALL SELECT a FROM y WHERE a = 2")
        assertEquals(listOf("query"), union.map { it.kind })
    }

    @Test
    fun `what is not a SELECT stays one piece`() {
        assertEquals(1, QueryParts.of("SHOW TABLES").size)
        assertFalse(QueryParts.scope("INSERT INTO t SELECT 1") != null)
    }

    @Test
    fun `the values of a run are its strings and numbers, not tuple positions or names`() {
        assertEquals(
            listOf("'2026-11-28 09:00:00'", "0", "1.5", "'it''s'", "100"),
            QueryParts.literals("SELECT a.d.1, col2 FROM t1 WHERE ts >= toDateTime('2026-11-28 09:00:00') AND mil = 0 AND x > 1.5 AND s = 'it''s' LIMIT 100"),
        )
    }
}
