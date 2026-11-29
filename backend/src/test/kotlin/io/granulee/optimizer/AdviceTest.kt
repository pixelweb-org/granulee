package io.granulee.optimizer

import io.granulee.explain.IndexStep
import io.granulee.explain.QueryExplain
import io.granulee.sql.QueryParts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdviceTest {
    private fun text(sql: String) = AdviceRules.fromText(QueryParts.scope(sql)!!)

    @Test
    fun `counting the groups of a subquery becomes uniqExact`() {
        val a = text("SELECT count(*) FROM (SELECT hex FROM flights.positions WHERE mil = 1 GROUP BY hex)").single()
        assertEquals("count-of-groups", a.rule)
        assertEquals("SELECT uniqExact(hex)\nFROM flights.positions WHERE mil = 1", a.rewrite)
        // Cut out of a query the server laid out, the inner lines move left with it.
        val laidOut = text("SELECT count()\nFROM\n(\n    SELECT hex\n    FROM p\n    WHERE mil = 1\n    GROUP BY hex\n)").single()
        assertEquals("SELECT uniqExact(hex)\nFROM p\nWHERE mil = 1", laidOut.rewrite)
        assertTrue(a.runnable)
        assertEquals("root.1", a.part)
    }

    @Test
    fun `one group per pair, counted per key, becomes uniqExact per key`() {
        val sql = "SELECT count(hex) AS n, mode FROM ( SELECT hex, mode FROM ( SELECT hex, mode FROM t ARRAY JOIN modes AS mode WHERE ts >= 1 ) GROUP BY hex, mode ) GROUP BY mode LIMIT 5"
        val a = text(sql).single()
        assertEquals("SELECT uniqExact(hex) AS n, mode\nFROM ( SELECT hex, mode FROM t ARRAY JOIN modes AS mode WHERE ts >= 1 )\nGROUP BY mode\nLIMIT 5", a.rewrite)
    }

    @Test
    fun `a subquery that does more than make rows distinct is left alone`() {
        // The inner query aggregates, filters its groups, or the outer one filters them.
        assertTrue(text("SELECT count() FROM (SELECT hex, max(ts) FROM t GROUP BY hex)").isEmpty())
        assertTrue(text("SELECT count() FROM (SELECT hex FROM t GROUP BY hex HAVING count() > 1)").isEmpty())
        assertTrue(text("SELECT count() FROM (SELECT hex FROM t GROUP BY hex) WHERE hex != ''").isEmpty())
        assertTrue(text("SELECT sum(1) FROM (SELECT hex FROM t GROUP BY hex)").isEmpty())
        assertTrue(text("SELECT count() FROM t WHERE a = 1").isEmpty())
    }

    @Test
    fun `an ORDER BY in a joined subquery is thrown away, one with a LIMIT is not`() {
        val a = text("SELECT a.t FROM (SELECT max(ts) AS t FROM p WHERE x = 1 GROUP BY hex ORDER BY t DESC) a LEFT JOIN q ON q.hex = a.hex LIMIT 10").single()
        assertEquals("order-in-subquery", a.rule)
        // The LIMIT outside is what the order was for: the ORDER BY moves next to it, named through the subquery's alias.
        assertEquals("SELECT a.t FROM (SELECT max(ts) AS t FROM p WHERE x = 1 GROUP BY hex) a LEFT JOIN q ON q.hex = a.hex ORDER BY a.t DESC\nLIMIT 10", a.rewrite)
        // Where the outer query groups, no order survives and the sort only goes away.
        val grouped = text("SELECT k, count() FROM (SELECT k FROM p WHERE x = 1 ORDER BY ts) GROUP BY k").single()
        assertEquals("SELECT k, count() FROM (SELECT k FROM p WHERE x = 1) GROUP BY k", grouped.rewrite)
        assertTrue(text("SELECT a.t FROM (SELECT ts AS t FROM p WHERE x = 1 ORDER BY t DESC LIMIT 5) a LEFT JOIN q ON q.hex = a.hex").isEmpty())
        // Nothing around it reorders: the order may well be meant.
        assertTrue(text("SELECT t FROM (SELECT ts AS t FROM p WHERE x = 1 ORDER BY t)").isEmpty())
    }

    @Test
    fun `a join on a subquery without a filter, and a star, are named without a rewrite`() {
        val found = text("SELECT * FROM events e LEFT JOIN (SELECT id, any(name) AS name FROM lookup GROUP BY id) l ON l.id = e.id WHERE e.d = 1")
        assertEquals(listOf("select-star", "unfiltered-join"), found.map { it.rule })
        assertTrue(found.all { it.rewrite == null && !it.runnable })
        assertEquals("root.1", found[1].part)
        assertTrue("reads lookup in full and groups it" in found[1].text, found[1].text)
        // count(*) is no star, and a filtered right side is no lookup of everything.
        assertTrue(text("SELECT count(*) FROM events e JOIN (SELECT id FROM lookup WHERE kind = 1) l ON l.id = e.id").isEmpty())
    }

    @Test
    fun `a plan that reads every granule is called by what the query does about it`() {
        val all = QueryExplain(granulesTotal = 5000, granulesRead = 5000)
        val filtered = AdviceRules.fromPlan(QueryParts.scope("SELECT count() FROM (SELECT a FROM db.t WHERE b = 1)"), all, listOf("db.t"), 12, 30).single()
        assertEquals("filter-reads-all" to "root.1", filtered.rule to filtered.part)
        val open = AdviceRules.fromPlan(QueryParts.scope("SELECT count() FROM t_buf"), all, listOf("db.t", "db.t_buf"), 12, 30).single()
        assertEquals("no-filter", open.rule)
        assertTrue("12 times in the last 30 days" in open.text, open.text)
        // A small table, a narrowed read and a failed plan say nothing.
        assertTrue(AdviceRules.fromPlan(null, QueryExplain(granulesTotal = 40, granulesRead = 40), listOf("db.t"), 1, 30).isEmpty())
        assertTrue(AdviceRules.fromPlan(null, QueryExplain(granulesTotal = 5000, granulesRead = 6), listOf("db.t"), 1, 30).isEmpty())
        assertTrue(AdviceRules.fromPlan(null, QueryExplain(error = "no"), listOf("db.t"), 1, 30).isEmpty())
    }

    @Test
    fun `generic exclusion search is named where the query still reads a real share of the table`() {
        fun plan(total: Long, handed: Long, after: Long) = QueryExplain(
            steps = listOf(
                IndexStep("minmax", "ts", "ts >= 1", 125, 2, total, handed, null),
                IndexStep("primary", "b", "b = 1", 2, 2, handed, after, "generic exclusion search"),
            ),
            granulesTotal = total, granulesRead = after,
        )
        val wide = AdviceRules.fromPlan(null, plan(4000, 4000, 3000), listOf("db.t"), 1, 30).single()
        assertEquals("generic-search", wide.rule)
        assertTrue("still reads 3,000 of the table's 4,000 granules" in wide.text && "(on b)" in wide.text, wide.text)
        // The key narrows the read well, generic search or not.
        assertNull(AdviceRules.fromPlan(null, plan(4000, 4000, 40), listOf("db.t"), 1, 30).firstOrNull())
        // An index before the key already left almost nothing: the key keeping all 152 of 152 costs nothing.
        assertNull(AdviceRules.fromPlan(null, plan(355_384, 152, 152), listOf("db.t"), 1, 30).firstOrNull())
    }

    @Test
    fun `a query on a Buffer table that the table would answer from a projection is told so, and keeps its GROUP BY`() {
        val sql = "SELECT count(*) FROM (SELECT hex FROM db.t_buf GROUP BY hex)"
        val onTable = "SELECT count(*) FROM (SELECT hex FROM `db`.`t` GROUP BY hex)"
        val names = listOf("db.t", "db.t_buf")
        val fromProjection = QueryExplain(granulesTotal = 81, granulesRead = 81, projection = "c_hex")
        val advice = AdviceRules.of(QueryParts.scope(sql), sql, onTable, fromProjection, names, 12, 30)
        // The projection answers the GROUP BY; uniqExact would lose it.
        assertEquals(listOf("through-buffer"), advice.map { it.rule })
        assertEquals(onTable, advice.single().rewrite)
        assertTrue("db.t_buf, a Buffer table in front of db.t" in advice.single().text && "from the projection c_hex" in advice.single().text, advice.single().text)

        // Named directly, the same query has nothing to be told, and still no uniqExact.
        assertTrue(AdviceRules.of(QueryParts.scope(onTable), onTable, onTable, fromProjection, names, 12, 30).isEmpty())
        // Without a projection the groups are built to be counted, on the table or through the buffer.
        val plain = QueryExplain(granulesTotal = 5000, granulesRead = 40)
        assertEquals(listOf("count-of-groups"), AdviceRules.of(QueryParts.scope(sql), sql, onTable, plain, names, 12, 30).map { it.rule })
    }

    @Test
    fun `a bare count on a Buffer table reads the table where the table itself would not read a row`() {
        val names = listOf("db.t", "db.t_buf")
        fun rules(sql: String, onTable: String, plan: QueryExplain = QueryExplain()) = AdviceRules.of(QueryParts.scope(sql), sql, onTable, plan, names, 5, 30).map { it.rule }
        assertEquals(listOf("through-buffer"), rules("SELECT count(*) FROM db.t_buf", "SELECT count(*) FROM `db`.`t`"))
        // A filter makes it a read like any other, and a plan that failed says nothing.
        assertTrue(rules("SELECT count(*) FROM db.t_buf WHERE a = 1", "SELECT count(*) FROM `db`.`t` WHERE a = 1").isEmpty())
        assertTrue(rules("SELECT count(*) FROM db.t_buf", "SELECT count(*) FROM `db`.`t`", QueryExplain(error = "no")).isEmpty())
        assertTrue(rules("SELECT count(*) FROM db.t", "SELECT count(*) FROM db.t").isEmpty())
    }
}

class RunGuardTest {
    @Test
    fun `only one SELECT is sent, and it is sent read-only with a time limit`() {
        assertEquals("WITH 1 AS x SELECT x", select("  WITH 1 AS x SELECT x; "))
        assertEquals("SELECT 1", select("/* note */ SELECT 1 FORMAT JSON").substringAfter("*/ "))
        assertEquals("SELECT 1", select("SELECT 1\nFORMAT `Null`"))
        listOf("", "INSERT INTO t SELECT 1", "DROP TABLE t", "EXPLAIN SELECT 1", "-- SELECT\nALTER TABLE t DELETE WHERE 1", "SELECT 1" + " ".repeat(30_000) + ", 2").forEach {
            kotlin.test.assertFailsWith<io.granulee.BadRequestException>(it.take(30)) { select(it) }
        }
        assertEquals("1", LIMITS["readonly"])
        assertEquals("10", LIMITS["max_execution_time"])
    }
}
