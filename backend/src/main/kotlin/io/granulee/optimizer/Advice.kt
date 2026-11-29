package io.granulee.optimizer

import io.granulee.Fmt
import io.granulee.explain.QueryExplain
import io.granulee.sql.SelectScope

/** One thing about a query that can be written better, and the piece of the query it is about. */
data class Advice(
    val rule: String,
    val severity: Int, // 2: costs the most, look at it first; 1: worth a look
    val title: String,
    val text: String,
    val part: String, // key of the QueryPart it is about
    val rewrite: String?, // the full query rewritten, where the rule can write it
    val runnable: Boolean, // the rewrite is a SELECT that can be run next to the original
)

/**
 * The rules. Each one reads the text of a query, or the plan ClickHouse made for it, and speaks up only for a
 * pattern it is sure of: an advice that is wrong half of the time is worse than none.
 */
internal object AdviceRules {

    /**
     * Everything the rules say about one query. `sql` is the query as it is written and `onTable` the same with the
     * table itself where it names a Buffer table in front of it; `plan` is the plan of `onTable`.
     */
    fun of(root: SelectScope?, sql: String, onTable: String, plan: QueryExplain, names: List<String>, runs: Long?, days: Int): List<Advice> {
        val text = root?.let { fromText(it) }.orEmpty()
        // A GROUP BY that a projection answers is cheaper than any way of writing the query without it.
        val kept = if (plan.projection != null) text.filter { it.rule != "count-of-groups" } else text
        return (kept + listOfNotNull(throughBuffer(root, sql, onTable, plan, names)) + fromPlan(root, plan, names, runs, days)).sortedByDescending { it.severity }
    }

    /**
     * A query on a Buffer table that the table behind it would answer from a projection or from its row counts.
     * Through the Buffer table ClickHouse uses neither, so the plan of the table says less than the query costs.
     */
    private fun throughBuffer(root: SelectScope?, sql: String, onTable: String, plan: QueryExplain, names: List<String>): Advice? {
        if (onTable == sql || plan.error != null) return null
        val buffers = names.drop(1)
        val counted = root != null && plan.granulesTotal == null && root.children.isEmpty() && root.joins.isEmpty() &&
            root.fromTable?.replace("`", "")?.let { t -> buffers.any { it == t || it.substringAfter('.') == t } } == true &&
            root.whereAt < 0 && root.prewhereAt < 0 && root.groupAt < 0 && root.selectItems.size == 1 && root.tokens[root.selectItems[0].first].word("count")
        val answered = plan.projection?.let { "from the projection $it" } ?: if (counted) "from the row counts of its parts, without reading a row" else return null
        val table = names.first()
        val buffer = buffers.firstOrNull { it.substringAfter('.') in sql } ?: "a Buffer table"
        return Advice(
            "through-buffer", 2, "Through the Buffer table the query reads the whole table",
            "The query names $buffer, a Buffer table in front of $table. Asked of $table itself, ClickHouse answers it $answered. Through the Buffer table it does neither " +
                "and reads the table's rows instead, so the plan shown here is the table's, not what this query costs. If the result can do without the rows that are " +
                "still in the buffer, name $table in the query.",
            "root", onTable, true,
        )
    }

    fun fromText(root: SelectScope): List<Advice> =
        all(root).flatMap { s -> listOfNotNull(countOfGroups(root, s), orderInSubquery(root, s), star(s)) + unfilteredJoins(s) }

    private fun all(s: SelectScope): List<SelectScope> = listOf(s) + s.children.flatMap { all(it) }

    private fun replaced(root: SelectScope, a: Int, b: Int, text: String): String =
        (root.sql.substring(0, root.tokens[a].start).trimEnd() + (if (text.isEmpty()) "" else "\n") + text + root.sql.substring(root.tokens[b - 1].end)).trim()

    /** Text cut out of a laid-out query, moved left by what its lines after the first are indented by. */
    private fun outdented(text: String): String {
        val lines = text.lines()
        val indent = lines.drop(1).filter { it.isNotBlank() }.minOfOrNull { line -> line.length - line.trimStart().length } ?: 0
        return (listOf(lines.first()) + lines.drop(1).map { it.drop(indent.coerceAtMost(it.length - it.trimStart().length)) }).joinToString("\n")
    }

    /** The items as plain column names, or null when one of them is anything else. */
    private fun names(s: SelectScope, items: List<IntRange>): List<String>? = items.map { r ->
        if (r.count() != 1 || s.tokens[r.first].kind !in "wq") return null
        s.tokens[r.first].text.trim('`', '"')
    }

    /**
     * SELECT count() FROM (SELECT a FROM t GROUP BY a), with or without keys the outer query groups by again:
     * the inner query only makes the rows distinct, so uniqExact counts them in one pass.
     */
    private fun countOfGroups(root: SelectScope, s: SelectScope): Advice? {
        if (s.compound || s.fromAt < 0 || s.joins.isNotEmpty() || s.whereAt >= 0 || s.prewhereAt >= 0 || s.havingAt >= 0 || s.orderAt >= 0) return null
        if (s.at("ARRAY") >= 0 || s.at("SETTINGS") >= 0 || s.at("WITH") >= 0) return null
        val c = s.childAt(s.fromAt) ?: return null
        if (c.compound || c.groupAt < 0 || c.havingAt >= 0 || c.limitAt >= 0 || c.orderAt >= 0 || c.at("WITH") >= 0 || c.at("SETTINGS") >= 0) return null
        if (c.tokens.getOrNull(c.selectAt + 1)?.word("DISTINCT") == true) return null
        val inner = names(c, c.selectItems) ?: return null
        if (inner.toSet() != names(c, c.groupItems)?.toSet()) return null

        val keys = names(s, s.groupItems) ?: return null
        if (!inner.containsAll(keys)) return null
        val counted = inner - keys.toSet()
        if (counted.isEmpty()) return null
        val call = "uniqExact(${counted.joinToString(", ")})"
        var counts = 0
        val list = s.selectItems.map { r ->
            val t = s.tokens
            when {
                r.count() == 1 && t[r.first].kind in "wq" && t[r.first].text.trim('`', '"') in keys -> s.text(r.first, r.last + 1)
                t[r.first].word("count") && t.getOrNull(r.first + 1)?.kind == '(' -> {
                    val close = (r.first + 2..r.last).firstOrNull { t[it].kind == ')' && t[it].depth == s.depth } ?: return null
                    val inside = (r.first + 2 until close).map { t[it].text.trim('`', '"') }
                    if (inside.size > 1 || (inside.size == 1 && inside[0] != "*" && inside[0] !in inner)) return null
                    counts++
                    call + (if (close < r.last) " " + s.text(close + 1, r.last + 1) else "")
                }
                else -> return null
            }
        }
        if (counts == 0) return null
        val rewritten = buildString {
            append("SELECT ").append(list.joinToString(", ")).append('\n').append(outdented(c.text(c.fromAt, c.groupAt)))
            if (keys.isNotEmpty()) append("\nGROUP BY ").append(s.text(s.groupAt + 2, s.clauseEnd(s.groupAt)))
            if (s.limitAt >= 0) append('\n').append(s.text(s.limitAt, s.to))
        }
        val what = counted.joinToString(", ")
        return Advice(
            "count-of-groups", 2, "Count distinct values directly",
            "The inner query builds one group per $what only so that the outer query can count them. uniqExact($what) does the same in one pass " +
                "without building the groups first. If an estimate within about 1% is enough, uniq is faster again.",
            c.key, replaced(root, s.from, s.to, rewritten), true,
        )
    }

    /** An ORDER BY in a subquery without LIMIT, where the outer query joins, groups or sorts: the sort is thrown away. */
    private fun orderInSubquery(root: SelectScope, s: SelectScope): Advice? {
        val p = s.parent ?: return null
        if (s.compound || s.orderAt < 0 || s.limitAt >= 0) return null
        val end = s.clauseEnd(s.orderAt)
        if (s.at("FILL", start = s.orderAt, end = end) >= 0) return null
        val why = when {
            s.role == "in" -> "only asks whether a value is in it"
            p.joins.isNotEmpty() -> "joins it"
            p.groupAt >= 0 -> "groups its rows"
            p.orderAt >= 0 -> "sorts again"
            else -> return null
        }
        val name = s.alias ?: "the subquery"
        // Where a LIMIT further out is what the order was meant for, the ORDER BY moves next to it instead of going away.
        val limited = s.role == "from" && p.limitAt >= 0 && p.orderAt < 0 && p.groupAt < 0 && !p.compound
        val innerStart = root.tokens[s.orderAt].start
        val innerEnd = root.tokens[end - 1].end
        val rewrite = if (limited) {
            val order = s.items(s.orderAt + 2, end).joinToString(", ") { r ->
                val plain = s.tokens[r.first].kind in "wq" && s.tokens.getOrNull(r.first + 1)?.takeIf { r.first + 1 <= r.last }?.let { it.kind == '(' || it.text == "." } != true
                (if (plain && s.alias != null) "${s.alias}." else "") + s.text(r.first, r.last + 1)
            }
            val at = root.tokens[p.limitAt].start
            root.sql.substring(0, innerStart).trimEnd() + root.sql.substring(innerEnd, at) + "ORDER BY $order\n" + root.sql.substring(at)
        } else {
            replaced(root, s.orderAt, end, "")
        }
        return Advice(
            "order-in-subquery", 1, "The ORDER BY inside $name does not order the result",
            "${s.text(s.orderAt, end)} sits inside the subquery, but the query around it $why. ClickHouse does not promise to keep a subquery's order through that, " +
                (if (limited) "so the LIMIT outside may return any rows instead of the first ones. Put the ORDER BY next to the LIMIT." else "so the sort costs time and its result is thrown away."),
            s.key, rewrite, true,
        )
    }

    private fun star(s: SelectScope): Advice? {
        val table = s.fromTable ?: return null
        if (s.selectItems.none { r -> s.tokens[r.first].text == "*" || (r.count() == 3 && s.tokens[r.last].text == "*" && s.tokens[r.last - 1].text == ".") }) return null
        return Advice(
            "select-star", 1, "SELECT * reads every column of $table",
            "ClickHouse stores each column in files of its own, so a query that names only the columns it needs reads less from disk. " +
                "With * it reads all of them, and it starts reading new ones the day a column is added.",
            s.key, null, false,
        )
    }

    /** A JOIN whose right side is a subquery without any filter: the whole table behind it is read on every run. */
    private fun unfilteredJoins(s: SelectScope): List<Advice> = s.children.filter { it.role == "join" }.mapNotNull { c ->
        val table = c.fromTable ?: return@mapNotNull null
        if (c.compound || c.whereAt >= 0 || c.prewhereAt >= 0 || c.limitAt >= 0) return@mapNotNull null
        val name = c.alias ?: "the joined subquery"
        Advice(
            "unfiltered-join", 1, "The join reads all of $table on every run",
            "${name.replaceFirstChar { it.uppercase() }} has no filter, so every run reads $table in full${if (c.groupAt >= 0) " and groups it" else ""} to build the right side of the join. " +
                "If it is a lookup by key, a dictionary keeps it in memory and dictGet answers by key without a join. Otherwise filter the right side by the keys the left side returns.",
            c.key, null, false,
        )
    }

    /**
     * What the plan on the production table says. `names` are the names queries reach the table by,
     * `runs` how often the shape ran in the `days` of the log window; null for a query the log does not know.
     */
    fun fromPlan(root: SelectScope?, plan: QueryExplain, names: List<String>, runs: Long?, days: Int): List<Advice> {
        val total = plan.granulesTotal ?: return emptyList()
        val read = plan.granulesRead ?: return emptyList()
        if (plan.error != null || total < MIN_GRANULES) return emptyList()
        val reader = root?.let { r -> all(r).firstOrNull { s -> s.fromTable?.replace("`", "")?.let { t -> names.any { it == t || it.substringAfter('.') == t } } == true } }
        val part = reader?.key ?: "root"
        if (read >= total && plan.projection == null) {
            val filtered = reader?.let { it.whereAt >= 0 || it.prewhereAt >= 0 } ?: false
            return listOf(
                if (filtered) {
                    Advice(
                        "filter-reads-all", 2, "The filter does not narrow the read",
                        "ClickHouse reads all ${Fmt.count(total)} granules of the table for this query: neither the sorting key nor a skip index can use its filter. " +
                            "The Indexes & projections tab shows which columns the logged queries filter on and proposes skip indexes to try in a trial.",
                        part, null, false,
                    )
                } else {
                    Advice(
                        "no-filter", 2, "Every run reads the whole table",
                        "There is no filter on the table, so all ${Fmt.count(total)} granules are read each time" +
                            (if (runs == null) ". " else ", and the query ran ${Fmt.count(runs)} times in the last $days days. ") +
                            "If the answer changes slowly, a projection or a materialized view that keeps the aggregate can answer it from a few rows.",
                        part, null, false,
                    )
                },
            )
        }
        // Generic exclusion search is only worth a word where the query still reads a real share of the table:
        // an index before it (min-max, partition) may already have cut the read down to almost nothing.
        val primary = plan.steps.firstOrNull { it.kind == "primary" && it.searchAlgorithm?.contains("generic", ignoreCase = true) == true }
        if (primary != null && primary.granulesAfter * 2 > primary.granulesBefore && read >= MIN_GRANULES && read * WIDE_READ > total) {
            return listOf(
                Advice(
                    "generic-search", 1, "The filter does not start at the first sorting-key column",
                    "The query still reads ${Fmt.count(read)} of the table's ${Fmt.count(total)} granules. ClickHouse searches the primary key with generic exclusion search " +
                        "(on ${primary.name}), which keeps ${Fmt.count(primary.granulesAfter)} of the ${Fmt.count(primary.granulesBefore)} granules it is handed. " +
                        "A filter on the first key column lets it use binary search instead. Where the query cannot change, the table's recommendations say whether another sorting key fits its queries better.",
                    part, null, false,
                ),
            )
        }
        return emptyList()
    }

    // Below this a table is a few megabytes and reading all of it is not worth a word.
    private const val MIN_GRANULES = 100L

    // A read counts as wide from one granule in this many.
    private const val WIDE_READ = 20L
}
