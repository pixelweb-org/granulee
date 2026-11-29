package io.granulee.optimizer

import io.granulee.explain.QueryExplain
import io.granulee.sql.QueryPart

/** One logged query shape, taken apart: what the Query optimizer tab lists and opens. */
data class OptimizerQuery(
    val label: String, // "Q1" is the shape that took the most time
    val hash: String,
    val normalized: String,
    val sql: String, // the latest run as it was sent, with its values
    val database: String, // the default database of the session that ran it
    val count: Long,
    val medianMs: Double,
    val p95Ms: Double,
    val totalMs: Long,
    val avgReadRows: Long,
    val avgResultRows: Long,
    val values: List<String>, // the strings and numbers written into that run
    val parts: List<QueryPart>,
    val advice: List<Advice>,
    val granulesRead: Long?, // of this table, as ClickHouse plans the query now
    val granulesTotal: Long?,
)

data class TableQueries(
    val available: Boolean,
    val message: String?, // why there is nothing to list
    val windowDays: Int,
    val shapes: Long, // every SELECT shape of the window, listed or not
    val totalMs: Long, // the time all of them took together
    val user: String, // the ClickHouse user parts are run as
    val queries: List<OptimizerQuery>,
)

/** A query that was handed in instead of read from the log, taken apart the same way. */
data class QueryAnalysis(
    val sql: String,
    val parts: List<QueryPart>,
    val advice: List<Advice>,
    val plan: QueryExplain, // carries the error when ClickHouse cannot plan the query, such as a syntax error
)

data class PartRequest(val sql: String = "", val database: String? = null)

data class CompareRequest(val original: String = "", val rewrite: String = "", val database: String? = null)

/** What one run of a part cost. */
data class PartRun(
    val ms: Double? = null,
    val readRows: Long? = null,
    val readBytes: Long? = null,
    val resultRows: Long? = null,
    val memoryBytes: Long? = null,
    val error: String? = null,
)

data class PartRows(val columns: List<String>, val rows: List<List<String?>>, val more: Boolean, val error: String? = null)

/** A query and its rewrite, run in turns. */
data class Comparison(
    val originalMs: List<Double>,
    val rewriteMs: List<Double>,
    val originalRows: Long?,
    val rewriteRows: Long?,
    val sameResult: Boolean?, // null when the results could not be compared
    val verdict: String, // faster | slower | unclear: clear only when no run of one took as long as a run of the other
    val error: String?,
)
