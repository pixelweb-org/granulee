package io.granulee.mcp

import io.granulee.BadRequestException
import io.granulee.NotFoundException
import io.granulee.explorer.ExplorerService
import io.granulee.explorer.RecommendationService
import io.granulee.index.IndexUsageService
import io.granulee.optimizer.QueryOptimizerService
import io.granulee.scan.SnapshotStore
import io.granulee.source.SourceService
import io.granulee.source.toDto
import io.granulee.trial.TrialService
import io.granulee.usage.UsageService
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

/** One argument of a tool. Every argument is text. */
class McpParam(val name: String, val description: String, val required: Boolean = true)

/** What an agent sent with a call. */
class McpArgs(private val values: Map<String, Any?>) {
    fun optional(name: String): String? = values[name]?.toString()?.trim()?.ifEmpty { null }

    fun text(name: String): String = optional(name) ?: throw BadRequestException("The argument '$name' is missing")
}

/**
 * A tool as an agent sees it and what it does. The answer is any object; it goes out as JSON.
 * `runsQueries` marks the tools that execute a statement on the user's server, which the user allows separately.
 */
class McpTool(
    val name: String,
    val title: String,
    val description: String,
    val params: List<McpParam>,
    val runsQueries: Boolean = false,
    val handler: (McpArgs) -> Any?,
)

/**
 * What an agent can do over MCP. Every tool calls the service the page's API calls for the same thing, as the
 * token's user, so it reaches that user's data sources and trials and nobody else's.
 *
 * There is on purpose no tool that starts a trial, changes a production table, touches a data source or returns
 * rows of a table: an agent reads, plans and, where its user allows it, times a SELECT.
 */
@Component
class McpTools(
    private val sources: SourceService,
    private val snapshots: SnapshotStore,
    private val explorer: ExplorerService,
    private val recommendations: RecommendationService,
    private val usage: UsageService,
    private val indexes: IndexUsageService,
    private val trials: TrialService,
    private val optimizer: QueryOptimizerService,
    private val mapper: JsonMapper,
) {
    private val source = McpParam("source", "Id of the data source, from list_sources.")
    private val database = McpParam("database", "ClickHouse database of the table.")
    private val table = McpParam("table", "Table name, without the database.")
    private val ofTable = listOf(source, database, table)
    private val defaultDatabase = McpParam(
        "default_database", "The database unqualified table names in the query belong to, as the application's connection has it set.", required = false,
    )

    val all: List<McpTool> = listOf(
        McpTool(
            "list_sources", "List data sources",
            "The ClickHouse servers this Granulee user has registered, with the state of the last scan. Start here: every other tool takes a source id.",
            emptyList(),
        ) { _ ->
            val now = Instant.now()
            sources.all().map { doc(it.toDto(snapshots.of(it.id), now)).keep("id", "name", "host", "port", "status", "lastScan", "tables", "compressedBytes", "queryLogWindowDays", "trialsEnabled", "scratchDatabase", "queryLog") }
        },
        McpTool(
            "list_tables", "List tables",
            "The tables of a data source as the last scan saw them, largest first, with their size and the number of open recommendations ('findings').",
            listOf(source, McpParam("database", "Only the tables of this database.", required = false)),
        ) { args ->
            val id = args.text("source")
            val names = args.optional("database")?.let(::listOf) ?: explorer.databases(id).databases.map { it.name }
            val tables = names.flatMap { explorer.database(id, it).tables }.sortedByDescending { it.compressedBytes }
            mapOf("tables" to tables.take(MAX_TABLES), "total" to tables.size)
        },
        McpTool(
            "get_table", "Get a table's schema",
            "A table as the server has it now: CREATE statement, engine, partition, sorting and primary key, columns with types, codecs and sizes, skip indexes and projections.",
            ofTable,
        ) { args -> doc(explorer.table(args.text("source"), args.text("database"), args.text("table"))).cap("partitionStats", MAX_ITEMS) },
        McpTool(
            "get_recommendations", "Get storage recommendations",
            "What Granulee recommends to change about a table's storage (partitioning, sorting key, codecs, data types, skip indexes): the reason, the expected effect, " +
                "the SQL, the bytes it would save and the logged queries it is based on. 'changeKind' says how heavy the change is: online, mutation or rebuild.",
            ofTable,
        ) { args ->
            val found = recommendations.of(args.text("source"), args.text("database"), args.text("table"))
            doc(found).also { it["latestTrial"] = found.latestTrial?.let { t -> mapOf("id" to t.id, "name" to t.name, "status" to t.status, "createdAt" to t.createdAt) } }
        },
        McpTool(
            "get_table_usage", "Get how a table is used",
            "How a table was queried in the query-log window: counts and timings, the most frequent SELECT shapes, which columns are read and filtered on, and columns nobody reads.",
            ofTable,
        ) { args -> doc(usage.usage(args.text("source"), args.text("database"), args.text("table"))).also { it.remove("days") }.cap("queries", MAX_ITEMS).shorten("queries", "query") },
        McpTool(
            "get_index_usage", "Get how keys and indexes are used",
            "What the primary key, the partition key, each skip index and each projection do for the table's logged queries, measured with EXPLAIN, and the skip indexes Granulee proposes.",
            ofTable,
        ) { args ->
            doc(indexes.usage(args.text("source"), args.text("database"), args.text("table"))).cap("queries", MAX_ITEMS).shorten("queries", "query").also { usage ->
                usage.items("queries").forEach { q -> (q["plan"] as? MutableMap<*, *>)?.remove("pipeline") }
            }
        },
        McpTool(
            "list_costly_queries", "List a table's costliest queries",
            "The query optimizer's list for a table: the SELECT shapes from system.query_log that took the most time in total (Q1 is the costliest), with run count, timings, " +
                "rows read, how many granules ClickHouse plans to read now, and the titles of the advice for each. Use get_query for the full text, the parts and the rewrites.",
            ofTable,
        ) { args ->
            val found = optimizer.queries(args.text("source"), args.text("database"), args.text("table"))
            mapOf(
                "available" to found.available, "message" to found.message, "windowDays" to found.windowDays, "shapes" to found.shapes, "totalMs" to found.totalMs,
                "queries" to found.queries.map { q ->
                    mapOf(
                        "label" to q.label, "hash" to q.hash, "defaultDatabase" to q.database, "count" to q.count, "medianMs" to q.medianMs, "p95Ms" to q.p95Ms, "totalMs" to q.totalMs,
                        "avgReadRows" to q.avgReadRows, "avgResultRows" to q.avgResultRows, "granulesRead" to q.granulesRead, "granulesTotal" to q.granulesTotal,
                        "normalized" to short(q.normalized), "advice" to q.advice.map { mapOf("rule" to it.rule, "severity" to it.severity, "title" to it.title) },
                    )
                },
            )
        },
        McpTool(
            "get_query", "Get one logged query in full",
            "One query of list_costly_queries: its latest run as it was sent, taken apart into subqueries, filters, joins and groupings, and the advice on writing it better. " +
                "An advice with a 'rewrite' carries the full rewritten query. To find it in the application's code, search for its table and column names: the literal values differ per run.",
            ofTable + McpParam("query", "The query's label (such as Q1) or its hash, from list_costly_queries."),
        ) { args ->
            val wanted = args.text("query")
            val found = optimizer.queries(args.text("source"), args.text("database"), args.text("table"))
            found.queries.firstOrNull { it.label.equals(wanted, ignoreCase = true) || it.hash == wanted }
                ?: throw NotFoundException("There is no query $wanted in the list of this table. ${found.message.orEmpty()}".trim())
        },
        McpTool(
            "analyze_query", "Analyze a query from code",
            "Takes a SELECT that is not in the query log yet, such as one in the application's code or a rewrite of yours, and returns its parts, the advice on it and the plan " +
                "ClickHouse makes for it (parts and granules read per index step, the projection used). Nothing is executed: the query is only planned with EXPLAIN, so a syntax " +
                "error or an unknown column shows up as plan.error. Replace bind parameters with realistic values first. Naming the table the query mainly reads adds the advice " +
                "that comes from the plan of that table.",
            listOf(
                source, McpParam("sql", "One SELECT statement (it may start with WITH)."),
                McpParam("database", "Database of the table the query mainly reads.", required = false),
                McpParam("table", "The table the query mainly reads, without the database.", required = false),
                defaultDatabase,
            ),
        ) { args ->
            val db = args.optional("database")
            optimizer.analyze(args.text("source"), args.text("sql"), args.optional("default_database") ?: db, db, args.optional("table"))
        },
        McpTool(
            "run_query", "Run a query and time it",
            "Executes one SELECT on the server, read-only and with a time limit of ten seconds, and returns what it cost: milliseconds, rows and bytes read, result rows, memory. " +
                "It never returns the rows themselves. Only available when the user has allowed agents to run queries.",
            listOf(source, McpParam("sql", "One SELECT statement (it may start with WITH)."), defaultDatabase),
            runsQueries = true,
        ) { args -> optimizer.run(args.text("source"), args.text("sql"), args.optional("default_database")) },
        McpTool(
            "compare_queries", "Compare a query with its rewrite",
            "Executes a query and a rewrite of it in turns, a warm-up and three measured runs each, read-only and with a time limit, then compares a checksum of their rows. " +
                "Returns the timings, whether both return the same result, and a verdict: faster, slower or unclear. Use it before proposing a rewrite as an improvement. " +
                "Only available when the user has allowed agents to run queries.",
            listOf(source, McpParam("original", "The query as it is now."), McpParam("rewrite", "The rewritten query."), defaultDatabase),
            runsQueries = true,
        ) { args -> optimizer.compare(args.text("source"), args.text("original"), args.text("rewrite"), args.optional("default_database")) },
        McpTool(
            "list_trials", "List trials",
            "The user's trials: measurements of a changed table schema on a sample of production rows, each with its state. Use get_trial for the result.",
            listOf(McpParam("source", "Only the trials of this data source.", required = false)),
        ) { args ->
            trials.list(args.optional("source")).trials.map {
                mapOf(
                    "id" to it.id, "name" to it.name, "sourceId" to it.sourceId, "sourceName" to it.sourceName, "database" to it.database, "table" to it.table,
                    "status" to it.status, "error" to it.error, "createdAt" to it.createdAt, "finishedAt" to it.finishedAt, "progress" to it.progress,
                )
            }
        },
        McpTool(
            "get_trial", "Get a trial and its result",
            "One trial: what was changed against the baseline (request), and once it has completed the result: size and speed metrics of baseline and candidate, " +
                "per-column sizes, each replayed query with its timings on both tables, and both CREATE statements.",
            listOf(McpParam("trial", "Id of the trial, from list_trials.")),
        ) { args ->
            doc(trials.find(args.text("trial"))).also { trial ->
                trial.remove("log")
                trial.remove("ownerId")
                (trial["result"] as? MutableMap<*, *>)?.let { result ->
                    @Suppress("UNCHECKED_CAST")
                    (result["queries"] as? List<MutableMap<String, Any?>>)?.forEach { q ->
                        q.remove("baseAnalyze")
                        q.remove("candAnalyze")
                        listOf("baseExplain", "candExplain", "plainExplain").forEach { key -> (q[key] as? MutableMap<*, *>)?.remove("pipeline") }
                    }
                }
            }
        },
        McpTool(
            "get_trial_plan", "Plan a new trial",
            "What a new trial of a table would start from: the current keys and columns, the type and codec Granulee suggests for each column with the alternatives, " +
                "the recommendations that can be tried, the recommended sample size, the free space of the scratch database and how many logged queries can be replayed. " +
                "Use it to propose a trial setup to the user. Starting a trial copies data on their server, so it is done by the user in Granulee, on the page 'setupPath' names; " +
                "there is no tool that starts one.",
            ofTable,
        ) { args ->
            val plan = trials.plan(args.text("source"), args.text("database"), args.text("table"))
            doc(plan).also { it["setupPath"] = "/trials/new?source=${url(plan.sourceId)}&database=${url(plan.database)}&table=${url(plan.table)}" }
        },
    )

    /** The answer of a tool as the text an agent reads. */
    fun json(value: Any?): String = mapper.writeValueAsString(value)

    @Suppress("UNCHECKED_CAST")
    private fun doc(value: Any): MutableMap<String, Any?> = mapper.convertValue(value, LinkedHashMap::class.java) as MutableMap<String, Any?>

    private fun MutableMap<String, Any?>.keep(vararg names: String) = also { keys.retainAll(names.toSet()) }

    @Suppress("UNCHECKED_CAST")
    private fun MutableMap<String, Any?>.items(name: String): List<MutableMap<String, Any?>> = (this[name] as? List<MutableMap<String, Any?>>).orEmpty()

    /** Keeps the first `max` entries of a list and says how many there were. */
    private fun MutableMap<String, Any?>.cap(name: String, max: Int) = also {
        val list = this[name] as? List<*> ?: return@also
        if (list.size > max) {
            this[name] = list.take(max)
            this[name + "Total"] = list.size
        }
    }

    private fun MutableMap<String, Any?>.shorten(list: String, field: String) = also { items(list).forEach { item -> (item[field] as? String)?.let { item[field] = short(it) } } }

    private fun short(text: String) = if (text.length > MAX_TEXT) text.take(MAX_TEXT) + "…" else text

    private fun url(text: String) = java.net.URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    private companion object {
        const val MAX_TABLES = 300
        const val MAX_ITEMS = 30
        const val MAX_TEXT = 2000
    }
}
