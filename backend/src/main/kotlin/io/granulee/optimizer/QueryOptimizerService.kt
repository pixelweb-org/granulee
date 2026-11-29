package io.granulee.optimizer

import io.granulee.BadRequestException
import io.granulee.clickhouse.ChConnection
import io.granulee.clickhouse.ChException
import io.granulee.clickhouse.ExecStats
import io.granulee.clickhouse.str
import io.granulee.explain.Explain
import io.granulee.explain.QueryExplain
import io.granulee.index.Projections
import io.granulee.scan.SystemTables
import io.granulee.source.SourceService
import io.granulee.sql.QueryParts
import io.granulee.sql.Sql
import io.granulee.sql.cleanQuery
import io.granulee.sql.rewriteBuffers
import io.granulee.sql.tokenize
import io.granulee.usage.LoggedShape
import io.granulee.usage.TableLog
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * The logged queries of one table, taken apart, with advice on how to write them better. Listing them plans each
 * one with EXPLAIN and executes nothing. Running a part or comparing a rewrite does execute it on the server: read-only,
 * with a time limit, and only when somebody asks for it.
 */
@Component
class QueryOptimizerService(private val sources: SourceService) {
    private val log = LoggerFactory.getLogger(QueryOptimizerService::class.java)

    fun queries(sourceId: String, database: String, table: String): TableQueries {
        val source = sources.find(sourceId)
        val ch = sources.connection(source)
        val days = source.queryLogWindowDays
        val via = SystemTables.bufferTables(ch)["$database.$table"].orEmpty()
        val names = listOf("$database.$table") + via
        val queryLog = TableLog(ch, days, names)

        fun none(available: Boolean, message: String) = TableQueries(available, message, days, 0, 0, source.username, emptyList())
        val shapes = try {
            // Older servers cannot lay a query out; they list it as it was sent.
            try {
                queryLog.costly(MAX_QUERIES, pretty = true)
            } catch (e: ChException) {
                queryLog.costly(MAX_QUERIES, pretty = false)
            }
        } catch (e: ChException) {
            log.info("query_log is not readable on {}: {}", source.name, e.message)
            return none(false, "system.query_log cannot be read on ${source.name}: ${e.message}")
        }
        if (shapes.isEmpty()) return none(true, "No SELECT on this table in the last $days days of query_log.")
        val (shapeCount, totalMs) = queryLog.selectShapes()

        val target = Sql.table(database, table)
        val projections = Projections.of(ch, database, table, days).map { it.name }.toSet()
        val planning = Explain.planned(ch) + mapOf("max_execution_time" to "30")
        val queries = shapes.mapIndexed { i, shape -> taken(ch, shape, "Q${i + 1}", names, via, target, projections, planning, days) }
        return TableQueries(true, null, days, shapeCount, totalMs, source.username, queries)
    }

    private fun taken(
        ch: ChConnection, shape: LoggedShape, label: String, names: List<String>, via: List<String>, target: String,
        projections: Set<String>, planning: Map<String, String>, days: Int,
    ): OptimizerQuery {
        val u = shape.usage
        val sql = cleanQuery(shape.example)
        val root = QueryParts.scope(sql)
        // A query on a Buffer table in front is planned against the table behind it.
        val plan = Explain.of(ch, rewriteBuffers(sql, via, target), names.first(), pipeline = false, settings = planning, projections = projections, database = shape.database)
        val advice = (root?.let { AdviceRules.fromText(it) }.orEmpty() + AdviceRules.fromPlan(root, plan, names, u.count, days)).sortedByDescending { it.severity }
        return OptimizerQuery(
            label, u.hash, u.query, sql, shape.database, u.count, u.medianMs, u.p95Ms, u.totalMs, u.avgReadRows, u.avgResultRows,
            QueryParts.literals(sql), root?.let { QueryParts.of(it) } ?: QueryParts.of(sql), advice, plan.granulesRead, plan.granulesTotal,
        )
    }

    fun run(sourceId: String, sql: String, database: String?): PartRun {
        val ch = sources.connection(sources.find(sourceId))
        val select = select(sql)
        return try {
            ch.exec(select, LIMITS + Explain.uncached(ch), database = database).let { PartRun(it.elapsedMs, it.readRows, it.readBytes, it.resultRows, it.memoryBytes) }
        } catch (e: ChException) {
            PartRun(error = e.message)
        }
    }

    /** The first rows a part returns. The server stops the query once it has them. */
    fun rows(sourceId: String, sql: String, database: String?): PartRows {
        val ch = sources.connection(sources.find(sourceId))
        val select = select(sql)
        return try {
            val all = ch.query(select, LIMITS + mapOf("max_result_rows" to MAX_ROWS.toString(), "result_overflow_mode" to "break"), database = database)
            val columns = all.firstOrNull()?.keys?.toList().orEmpty()
            PartRows(columns, all.take(MAX_ROWS).map { row -> columns.map { c -> row[c]?.toString()?.let { if (it.length > MAX_CELL) it.take(MAX_CELL) + "…" else it } } }, all.size >= MAX_ROWS)
        } catch (e: ChException) {
            PartRows(emptyList(), emptyList(), false, e.message)
        }
    }

    /** How ClickHouse would run a part: every table it reads, with the index steps. Nothing is executed. */
    fun explain(sourceId: String, database: String, table: String, sql: String, defaultDatabase: String?): QueryExplain {
        val ch = sources.connection(sources.find(sourceId))
        val select = select(sql)
        val via = SystemTables.bufferTables(ch)["$database.$table"].orEmpty()
        val planning = Explain.planned(ch) + mapOf("max_execution_time" to "30")
        return Explain.of(ch, rewriteBuffers(select, via, Sql.table(database, table)), null, pipeline = true, settings = planning, database = defaultDatabase)
    }

    /**
     * A query the log does not know, such as one in an application's code before it ever ran: its parts, the advice
     * and the plan. Naming the table it mainly reads adds what the plan says about that table. Nothing is executed.
     */
    fun analyze(sourceId: String, sql: String, defaultDatabase: String?, database: String?, table: String?): QueryAnalysis {
        val source = sources.find(sourceId)
        val ch = sources.connection(source)
        val select = select(sql)
        val root = QueryParts.scope(select)
        val planning = Explain.planned(ch) + mapOf("max_execution_time" to "30")
        val textAdvice = root?.let { AdviceRules.fromText(it) }.orEmpty()
        val parts = root?.let { QueryParts.of(it) } ?: QueryParts.of(select)
        if (database.isNullOrBlank() || table.isNullOrBlank()) {
            val plan = Explain.of(ch, select, null, pipeline = true, settings = planning, database = defaultDatabase)
            return QueryAnalysis(select, parts, textAdvice.sortedByDescending { it.severity }, plan)
        }
        val via = SystemTables.bufferTables(ch)["$database.$table"].orEmpty()
        val names = listOf("$database.$table") + via
        val projections = runCatching { Projections.of(ch, database, table, source.queryLogWindowDays).map { it.name }.toSet() }.getOrDefault(emptySet())
        val plan = Explain.of(ch, rewriteBuffers(select, via, Sql.table(database, table)), names.first(), pipeline = true, settings = planning, projections = projections, database = defaultDatabase)
        val advice = textAdvice + AdviceRules.fromPlan(root, plan, names, null, source.queryLogWindowDays)
        return QueryAnalysis(select, parts, advice.sortedByDescending { it.severity }, plan)
    }

    /**
     * Runs a query and its rewrite in turns, so that whatever else the server does meanwhile hits both alike; the
     * first run of each only warms up. Then asks both for a checksum of their rows.
     */
    fun compare(sourceId: String, original: String, rewrite: String, database: String?): Comparison {
        val ch = sources.connection(sources.find(sourceId))
        val a = select(original)
        val b = select(rewrite)
        val settings = LIMITS + Explain.uncached(ch)
        val runsA = ArrayList<ExecStats>()
        val runsB = ArrayList<ExecStats>()
        try {
            repeat(COMPARE_RUNS + 1) {
                runsA.add(ch.exec(a, settings, database = database))
                runsB.add(ch.exec(b, settings, database = database))
            }
        } catch (e: ChException) {
            val which = if (runsA.size > runsB.size) "The rewrite" else "The original"
            return Comparison(emptyList(), emptyList(), null, null, null, "unclear", "$which did not run: ${e.message}")
        }
        val msA = runsA.drop(1).map { it.elapsedMs }
        val msB = runsB.drop(1).map { it.elapsedMs }
        val sumA = checksum(ch, a, database)
        val sumB = checksum(ch, b, database)
        val verdict = when {
            msB.max() < msA.min() -> "faster"
            msB.min() > msA.max() -> "slower"
            else -> "unclear"
        }
        return Comparison(msA, msB, runsA.last().resultRows, runsB.last().resultRows, if (sumA == null || sumB == null) null else sumA == sumB, verdict, null)
    }

    /** Row count and an order-independent hash of every row, or null where the result cannot be hashed. */
    private fun checksum(ch: ChConnection, sql: String, database: String?): String? = try {
        ch.query("SELECT toString(count()) AS c, toString(sum(cityHash64(*))) AS h FROM (\n$sql\n)", LIMITS, database = database).firstOrNull()?.let { it.str("c") + "/" + it.str("h") }
    } catch (e: ChException) {
        null
    }

    private companion object {
        const val MAX_QUERIES = 30
        const val MAX_ROWS = 100
        const val MAX_CELL = 300
        const val COMPARE_RUNS = 3
    }
}

/** What every statement of the optimizer runs under: it cannot write, and it gives up after ten seconds. */
internal val LIMITS = mapOf("readonly" to "1", "max_execution_time" to "10")

/** The statement as it is sent, after making sure it is one SELECT. The read-only setting is what holds on the server. */
internal fun select(sql: String): String {
    val clean = cleanQuery(sql)
    if (clean.isBlank()) throw BadRequestException("There is no query to run.")
    if (clean.length > QueryParts.MAX_LENGTH) throw BadRequestException("The query is too long to run from here.")
    if (tokenize(clean).firstOrNull()?.word("SELECT", "WITH") != true) throw BadRequestException("Only a SELECT can be run here.")
    return clean
}
