# What Granulee does, in detail

## Scans

A scan reads system tables only (`system.tables`, `system.parts`, `system.columns`,
`system.parts_columns`, `system.data_skipping_indices`, `system.projections`, `system.projection_parts`,
`system.query_log`). Table data is not read. Every scan is kept as a snapshot, and the size of each
source is recorded over time.

**Without a query log** the scan still covers sizes, codecs, types, partitioning and file counts.
Granulee says per source why the log is unavailable (switched off, no read access, empty) and shows the
steps to switch it on.

## Recommendations

Recommendations cover partitioning, sorting keys, codecs, data types and skip indexes. Each one names
what it found, what it proposes and, where it can, an estimate of the saving. The estimates are just
that; a [trial](trials.md) measures them. A recommendation you do not want can be dismissed.

**What a query filters on** comes from ClickHouse itself: the scan runs `EXPLAIN QUERY TREE` for the most
frequent logged SELECTs, which resolves aliases, subqueries, CTEs and joins to the table's own columns.
The query is analysed, not run, and a read limit keeps a scalar subquery from reading rows. Where the
server cannot analyse a query (no `SELECT` on the table, a query on a view), Granulee reads the columns
off the query text after `WHERE` instead. Sorting-key recommendations rest on this.

## Usage

The Usage tab of a table shows how it was queried, from `system.query_log`: SELECT and INSERT volume,
which columns are read and which are filtered on, the most frequent query shapes and who runs them.

Every query shape has an **Analyse with EXPLAIN** button. It takes the latest run of that shape from the
log, with its real values, and asks ClickHouse how it would run it now: how many granules and parts it
reads, which index steps narrow it and by how much, whether a projection answers it, what moved to
`PREWHERE`, and the pipeline. The query is planned, not executed.

## Query optimizer

The Query optimizer tab of a table is about the queries, not the table: it lists the SELECT shapes that took
the most time in the query-log window, costliest first, and takes the picked one apart.

- **Parts.** The query is cut into its subqueries and the `WHERE`, `GROUP BY` and `JOIN` clauses of each.
  A query or a subquery can be run by itself, which shows where the time and the rows go: rows read and
  returned, time, data read. "Run every part" does that for all of them, and the bars then show each part
  against the full query. "Explain this part" plans it with `EXPLAIN indexes = 1`, and "Edit values" lets
  you run it with other values than the logged ones.
- **Advice.** Granulee checks the query's text and its plan for patterns it is sure of: groups that are
  built only to be counted (`uniqExact` instead), an `ORDER BY` in a subquery whose order the outer query
  throws away, a join against a subquery that reads its whole table, `SELECT *`, a filter that narrows
  nothing, a filter that misses the first sorting-key column, a query through a Buffer table that the table
  behind it would answer from a projection or from its row counts. Where the rule can write the query better it
  shows the rewrite.
- **Run both and compare** runs the original and the rewrite in turns, three counted runs each, and
  compares a checksum of their results. As in a trial, a rewrite is "clearly faster" only when none of its
  runs took as long as a run of the original.

Listing the queries plans each one with `EXPLAIN` and executes nothing. Running a part or a comparison
executes it on the server, when you ask for it: as the source's user, with `readonly = 1` and at most ten
seconds. Only a single `SELECT` is accepted. The advice comes from fixed rules, not from a language model,
so it says nothing about a query it does not recognise.

A coding agent can use the same list, parts and advice over MCP, and hand in a query from your code that
is not in the log yet; see [Agents (MCP)](mcp.md).

## Indexes and projections

The "Indexes & projections" tab of a table measures what is there instead of guessing.

- **Skip indexes**: the logged queries are planned with `EXPLAIN indexes = 1`, and the tab shows what each
  existing index drops. Columns that many queries filter on outside the sorting key become proposals for
  a new index, which a trial then tests.
- **Projections** are listed with their query, rows, size on disk, the parts they are built in and how
  many logged SELECTs ClickHouse answered from them.
- **Keys**: how many logged SELECTs the primary key and the partition key narrow. For the primary key it
  tells binary search from generic exclusion search: the second means a filter that does not start at the
  first sorting-key column.

Opening an index or a projection lists the query shapes that use it, each with its plan: the index steps
in order and the parts and granules every step left, how the primary index was searched, whether the read
runs in sorting-key order and what ClickHouse moved to `PREWHERE`.

### Candidate skip indexes

On servers that have `EXPLAIN WHATIF`, a candidate index is estimated before anything is built: each
candidate becomes a hypothetical index in a session, and ClickHouse says how many granules of every
logged query it would skip. The scan's own proposals are listed to start with, and you can add your own.

This reads table data (ClickHouse builds the candidate in memory) and only runs when you ask for it.

## Codecs

Codecs are chosen by measuring, not by rule. A codec is only as good as its fit to the values and to the
order they are stored in, so a trial can build one more scratch table that holds the largest columns once
per codec worth trying, in the candidate's row order, and weigh each variant.

The result names the codec to use per column: the cheapest to read back within 3% of the smallest, and
the one in place stays when it is among them. Every variant is shown with its size, ratio and, for the
ones in the running, the time of a full read. Tick the ones you want and "Set up a trial with these
picks" opens a follow-up trial: that trial's candidate with the picked codecs on top, so you see what
they do to inserts and queries together.

## Trials

See [Trials](trials.md).
