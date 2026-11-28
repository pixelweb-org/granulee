package io.granulee.sql

// A logged SELECT taken apart by its text: its subqueries, and the WHERE, GROUP BY and JOIN clauses of each.
// This is not a parser. It knows strings, comments, brackets and the words a clause starts with, which is enough
// to cut a query into pieces a person can read and run one at a time. What it cannot place it leaves in the piece
// it is part of.

/** One piece of text: a word, a quoted name ('q'), a string ('s'), a number ('n'), a bracket, a comma or any other sign ('o'). */
class Token(val kind: Char, val text: String, val start: Int, val end: Int, val depth: Int) {
    fun word(vararg any: String): Boolean = kind == 'w' && any.any { text.equals(it, ignoreCase = true) }
}

fun tokenize(sql: String): List<Token> {
    val out = ArrayList<Token>()
    val n = sql.length
    var i = 0
    var depth = 0
    while (i < n) {
        val c = sql[i]
        when {
            c.isWhitespace() -> i++
            sql.startsWith("--", i) -> i = sql.indexOf('\n', i).let { if (it < 0) n else it }
            sql.startsWith("/*", i) -> i = sql.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
            c == '\'' || c == '`' || c == '"' -> {
                val end = quoteEnd(sql, i)
                out.add(Token(if (c == '\'') 's' else 'q', sql.substring(i, end), i, end, depth))
                i = end
            }
            c == '(' -> { out.add(Token('(', "(", i, i + 1, depth)); depth++; i++ }
            c == ')' -> { depth = (depth - 1).coerceAtLeast(0); out.add(Token(')', ")", i, i + 1, depth)); i++ }
            c == ',' -> { out.add(Token(',', ",", i, i + 1, depth)); i++ }
            c.isDigit() -> {
                var end = i
                while (end < n && (sql[end].isLetterOrDigit() || sql[end] == '.' || sql[end] == '_')) end++
                out.add(Token('n', sql.substring(i, end), i, end, depth))
                i = end
            }
            c.isLetter() || c == '_' -> {
                var end = i
                while (end < n && (sql[end].isLetterOrDigit() || sql[end] == '_' || sql[end] == '$')) end++
                out.add(Token('w', sql.substring(i, end), i, end, depth))
                i = end
            }
            else -> { out.add(Token('o', c.toString(), i, i + 1, depth)); i++ }
        }
    }
    return out
}

private fun quoteEnd(sql: String, at: Int): Int {
    val quote = sql[at]
    var i = at + 1
    while (i < sql.length) {
        when {
            sql[i] == '\\' -> i += 2
            sql[i] == quote && i + 1 < sql.length && sql[i + 1] == quote -> i += 2
            sql[i] == quote -> return i + 1
            else -> i++
        }
    }
    return sql.length
}

private val NOT_AN_ALIAS = setOf(
    "ON", "USING", "LEFT", "RIGHT", "INNER", "FULL", "CROSS", "JOIN", "WHERE", "PREWHERE", "GROUP", "ORDER", "LIMIT", "HAVING", "UNION", "SETTINGS",
    "FORMAT", "ANY", "ALL", "ASOF", "SEMI", "ANTI", "GLOBAL", "ARRAY", "FINAL", "SAMPLE", "AND", "OR", "AS", "INTERSECT", "EXCEPT", "OFFSET", "WINDOW",
    "QUALIFY", "IN", "NOT", "THEN", "ELSE", "END", "BY", "WITH", "IS", "LIKE", "ILIKE", "BETWEEN", "DESC", "ASC", "WHEN", "OUTER", "PASTE",
)
private val JOIN_WORDS = arrayOf("LEFT", "RIGHT", "INNER", "FULL", "CROSS", "OUTER", "ANY", "ALL", "ASOF", "SEMI", "ANTI", "GLOBAL", "PASTE")

/**
 * One SELECT inside a query text: the whole query, or a subquery in brackets. `from` until `to` are its tokens,
 * and the ones at its own bracket depth are its own clauses; deeper ones belong to its expressions and subqueries.
 */
class SelectScope internal constructor(
    val sql: String,
    val tokens: List<Token>,
    val from: Int,
    val to: Int,
    val key: String, // "root", "root.2", …: a name that is the same every time the same text is taken apart
    val level: Int,
    val alias: String?,
    val role: String, // root | from | join | in | with | other: where the subquery stands in its parent
    val parent: SelectScope?,
) {
    val depth: Int = tokens[from].depth
    val children: List<SelectScope>

    init {
        val found = ArrayList<SelectScope>()
        var i = from
        while (i < to - 1) {
            if (tokens[i].kind == '(' && tokens[i + 1].word("SELECT", "WITH")) {
                var close = i + 1
                while (close < to && !(tokens[close].kind == ')' && tokens[close].depth == tokens[i].depth)) close++
                if (close > i + 1) {
                    val before = tokens.getOrNull(i - 1)?.takeIf { i - 1 >= from }
                    val cte = before?.word("AS") == true && i - 2 >= from && tokens[i - 2].kind in "wq"
                    val name = if (cte) tokens[i - 2].text else aliasAfter(close)
                    val role = when {
                        cte -> "with"
                        before?.word("FROM") == true -> "from"
                        before?.word("JOIN") == true -> "join"
                        before?.word("IN") == true -> "in"
                        else -> "other"
                    }
                    found.add(SelectScope(sql, tokens, i + 1, close, "$key.${found.size + 1}", level + 1, name?.trim('`', '"'), role, this))
                }
                i = close + 1
            } else {
                i++
            }
        }
        children = found
    }

    private fun aliasAfter(close: Int): String? {
        val next = tokens.getOrNull(close + 1)?.takeIf { close + 1 < to } ?: return null
        val named = if (next.word("AS")) tokens.getOrNull(close + 2)?.takeIf { close + 2 < to } else next
        return named?.takeIf { it.kind == 'q' || (it.kind == 'w' && it.text.uppercase() !in NOT_AN_ALIAS) }?.text
    }

    /** Where these words stand one after the other at this SELECT's own depth, or -1. */
    fun at(vararg words: String, start: Int = from, end: Int = to): Int {
        var i = start.coerceAtLeast(from)
        while (i + words.size <= end) {
            if (tokens[i].depth == depth && words.indices.all { tokens[i + it].word(words[it]) }) return i
            i++
        }
        return -1
    }

    private fun startsClause(i: Int): Boolean {
        val t = tokens[i]
        if (t.depth != depth || t.kind != 'w') return false
        return when (t.text.uppercase()) {
            "FROM", "PREWHERE", "WHERE", "HAVING", "WINDOW", "QUALIFY", "LIMIT", "OFFSET", "SETTINGS", "UNION", "INTERSECT", "EXCEPT", "FORMAT" -> true
            "GROUP", "ORDER" -> i + 1 < to && tokens[i + 1].word("BY")
            else -> false
        }
    }

    /** The token after the clause that starts at `i`. */
    fun clauseEnd(i: Int): Int {
        var k = i + 1
        while (k < to && !startsClause(k)) k++
        return k
    }

    fun text(a: Int = from, b: Int = to): String = if (a >= b) "" else sql.substring(tokens[a].start, tokens[b - 1].end)

    val selectAt: Int = at("SELECT")
    val fromAt: Int = if (selectAt < 0) -1 else at("FROM", start = selectAt)
    val whereAt: Int = if (fromAt < 0) -1 else at("WHERE", start = fromAt)
    val prewhereAt: Int = if (fromAt < 0) -1 else at("PREWHERE", start = fromAt)
    val groupAt: Int = if (selectAt < 0) -1 else at("GROUP", "BY", start = selectAt)
    val havingAt: Int = if (groupAt < 0) -1 else at("HAVING", start = groupAt)
    val orderAt: Int = if (selectAt < 0) -1 else at("ORDER", "BY", start = selectAt)
    val limitAt: Int = if (selectAt < 0) -1 else at("LIMIT", start = selectAt)

    /** Several SELECTs glued together: the clauses found here would be those of the first one only. */
    val compound: Boolean = at("UNION") >= 0 || at("INTERSECT") >= 0 || (fromAt >= 0 && at("EXCEPT", start = fromAt) >= 0)

    /** The token ranges between the commas at this depth, from `a` until `b`. */
    fun items(a: Int, b: Int): List<IntRange> {
        val out = ArrayList<IntRange>()
        var start = a
        for (i in a until b) {
            if (tokens[i].kind == ',' && tokens[i].depth == depth) {
                if (i > start) out.add(start until i)
                start = i + 1
            }
        }
        if (b > start) out.add(start until b)
        return out
    }

    val selectItems: List<IntRange>
        get() {
            if (selectAt < 0) return emptyList()
            val first = selectAt + 1 + (if (tokens.getOrNull(selectAt + 1)?.word("DISTINCT") == true) 1 else 0)
            return items(first, if (fromAt >= 0) fromAt else clauseEnd(selectAt))
        }

    val groupItems: List<IntRange> get() = if (groupAt < 0) emptyList() else items(groupAt + 2, clauseEnd(groupAt))

    /** The table after FROM as it is written, or null when the SELECT reads a subquery or has no FROM. */
    val fromTable: String?
        get() {
            if (fromAt < 0 || fromAt + 1 >= to || tokens[fromAt + 1].kind !in "wq") return null
            var end = fromAt + 1
            while (end + 2 < to && tokens[end + 1].text == "." && tokens[end + 2].kind in "wq") end += 2
            return text(fromAt + 1, end + 1) + (if (tokens.getOrNull(end + 1)?.kind == '(' && end + 1 < to) "(…)" else "")
        }

    /** Each JOIN of this SELECT as a token range, from its first word (LEFT, ANY, …) to the next JOIN or the end of FROM. */
    val joins: List<IntRange>
        get() {
            if (fromAt < 0) return emptyList()
            val end = clauseEnd(fromAt)
            val starts = (fromAt + 1 until end).filter { tokens[it].depth == depth && tokens[it].word("JOIN") && !tokens[it - 1].word("ARRAY") }.map { j ->
                var s = j
                while (s - 1 > fromAt && tokens[s - 1].depth == depth && tokens[s - 1].word(*JOIN_WORDS)) s--
                s
            }
            return starts.mapIndexed { n, s -> s until (starts.getOrNull(n + 1) ?: end) }
        }

    /** The subquery that starts right after token `i`, if one does. */
    fun childAt(i: Int): SelectScope? = children.firstOrNull { it.from == i + 2 }

    /** Text with every subquery of this SELECT folded to "( … )" and on one line: what fits a heading. */
    fun folded(a: Int, b: Int): String {
        val out = StringBuilder()
        var i = a
        while (i < b) {
            val child = children.firstOrNull { it.from - 1 == i }
            if (child != null) {
                out.append("( … ) ")
                i = child.to + 1
            } else {
                out.append(tokens[i].text)
                val next = tokens.getOrNull(i + 1)
                if (next != null && i + 1 < b && next.start > tokens[i].end) out.append(' ')
                i++
            }
        }
        return out.toString().trim()
    }
}

/** One piece of a query a person can look at alone. Queries and subqueries can also be run alone. */
data class QueryPart(
    val key: String,
    val level: Int, // how deep it sits inside the full query
    val kind: String, // query | subquery | filter | group | join
    val title: String,
    val note: String?,
    val sql: String,
    val runnable: Boolean,
)

object QueryParts {
    const val MAX_LENGTH = 20_000

    /** The SELECT a text holds, or null when it is something else, or too long to take apart. */
    fun scope(sql: String): SelectScope? {
        if (sql.length > MAX_LENGTH) return null
        val tokens = tokenize(sql)
        if (tokens.isEmpty() || !tokens[0].word("SELECT", "WITH")) return null
        return SelectScope(sql, tokens, 0, tokens.size, "root", 0, null, "root", null)
    }

    fun of(sql: String): List<QueryPart> = scope(sql)?.let { of(it) } ?: listOf(QueryPart("root", 0, "query", "Full query", null, sql, true))

    fun of(root: SelectScope): List<QueryPart> = ArrayList<QueryPart>().also { add(root, it) }

    private fun add(s: SelectScope, out: MutableList<QueryPart>) {
        val title = if (s.parent == null) "Full query" else s.alias ?: "Subquery ${s.key.substringAfterLast('.')}"
        val where = when (s.role) {
            "with" -> "named in WITH"
            "in" -> "inside IN ( … )"
            "join" -> "joined"
            else -> null
        }
        val reads = s.fromTable?.let { "reads $it" } ?: if (s.fromAt >= 0 && s.childAt(s.fromAt) != null) "reads a subquery" else null
        out.add(QueryPart(s.key, s.level, if (s.parent == null) "query" else "subquery", title, listOfNotNull(reads, where).joinToString(", ").ifEmpty { null }, s.text(), true))

        // The pieces under a SELECT in the order they are written. A JOIN is listed after the subquery it joins.
        val below = ArrayList<Pair<Int, () -> Unit>>()
        s.children.forEach { child -> below.add(s.tokens[child.from].start to { add(child, out) }) }
        if (!s.compound) {
            fun clause(at: Int, kind: String, word: String, skip: Int) {
                if (at < 0) return
                val end = s.clauseEnd(at)
                below.add(s.tokens[at].start to { out.add(QueryPart("${s.key}.$kind${if (word == "PREWHERE") "0" else ""}", s.level + 1, kind, word, short(s.folded(at + skip, end)), s.text(at, end), false)) })
            }
            clause(s.prewhereAt, "filter", "PREWHERE", 1)
            clause(s.whereAt, "filter", "WHERE", 1)
            clause(s.groupAt, "group", "GROUP BY", 2)
            s.joins.forEachIndexed { n, range ->
                val on = s.at("ON", start = range.first, end = range.last + 1).takeIf { it >= 0 } ?: s.at("USING", start = range.first, end = range.last + 1)
                val head = short(s.folded(range.first, if (on >= 0) on else range.last + 1), 60)
                val note = if (on >= 0) short(s.folded(on, range.last + 1)) else null
                below.add(s.tokens[range.last].end to { out.add(QueryPart("${s.key}.join${n + 1}", s.level + 1, "join", head, note, s.text(range.first, range.last + 1), false)) })
            }
        }
        below.sortedBy { it.first }.forEach { it.second() }
    }

    private fun short(text: String, max: Int = 140): String = if (text.length > max) text.take(max - 1) + "…" else text

    /** The values written into a query, in order: its strings and numbers. Tuple positions (`x.1`) are not values. */
    fun literals(sql: String, max: Int = 40): List<String> {
        val tokens = tokenize(sql.take(MAX_LENGTH))
        return tokens.filterIndexed { i, t -> t.kind == 's' || (t.kind == 'n' && tokens.getOrNull(i - 1)?.text != ".") }.take(max).map { if (it.text.length > 80) it.text.take(79) + "…" else it.text }
    }
}
