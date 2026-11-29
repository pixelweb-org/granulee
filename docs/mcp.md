# Agents (MCP)

Granulee is also an MCP server. A coding agent such as Claude Code connects to it and reads what you see in
the pages: the recommendations for a table, how it is used, your trials and their results, and the query
optimizer. That is what it needs to improve the queries in your code: it finds the costly ones, looks them
up in the repository, checks a rewrite against the plan ClickHouse makes for it, and, if you allow it,
times the rewrite next to the original.

Every user switches this on for themselves, and an agent reaches that user's data sources and trials only.

## Switching it on

1. Open **MCP access** in the sidebar.
2. Tick **Agents may connect with my tokens**.
3. **Create token**, named after the agent or the computer it is for. The token is shown once; Granulee
   keeps only a hash of it. Make one token per agent, so each can be revoked by itself.
4. Optionally tick **Agents may run queries to time them** (see [What an agent can do](#what-an-agent-can-do)).

## Connecting an agent

The endpoint is `/mcp` on the address you open Granulee at, for example `https://granulee.example.com/mcp`.
It speaks MCP's Streamable HTTP transport, and the agent sends the token as a header:
`Authorization: Bearer grn_…`.

Claude Code, in the project the agent works in:

```bash
claude mcp add --transport http granulee https://granulee.example.com/mcp --header "Authorization: Bearer grn_…"
```

Other agents take an MCP server entry of this shape; the file and the exact keys depend on the agent:

```json
{
  "mcpServers": {
    "granulee": {
      "type": "http",
      "url": "https://granulee.example.com/mcp",
      "headers": { "Authorization": "Bearer grn_…" }
    }
  }
}
```

The Claude desktop app's `claude_desktop_config.json` is not such a file: it only takes servers the app
starts with a command and skips an entry that has a `url`.

The dialog that shows a new token has both filled in. A configuration file with a token in it is a secret:
keep it out of the repository.

Then ask the agent, for example: *"Look at the costliest queries on analytics.events in Granulee, find them
in this codebase and propose rewrites."*

## What an agent can do

| Tool | What it returns |
| --- | --- |
| `list_sources` | Your data sources and the state of their last scan. |
| `list_tables` | The tables of a source, largest first, with the number of open recommendations. |
| `get_table` | A table's `CREATE` statement, keys, columns with types, codecs and sizes, skip indexes, projections. |
| `get_recommendations` | The recommendations for a table, with reason, effect, SQL and the logged queries behind them. |
| `get_table_usage` | How the table was queried in the log window: volume, frequent query shapes, columns read and filtered on. |
| `get_index_usage` | What the keys, skip indexes and projections do for the logged queries, and proposed indexes. |
| `list_costly_queries` | The query optimizer's list: the logged SELECT shapes that took the most time. |
| `get_query` | One of them in full: its parts, the advice and the rewrites. |
| `analyze_query` | The same for a query the agent hands in, such as one from your code that never ran, or its own rewrite. It is planned with `EXPLAIN`, not executed; a syntax error or an unknown column comes back as the plan's error. |
| `list_trials`, `get_trial` | Your trials, and the result of one: sizes, timings per replayed query, both `CREATE` statements. |
| `get_trial_plan` | What a new trial of a table would start from: the suggested type and codec per column, the options, the sample size, free scratch space. |
| `run_query` | Runs one `SELECT` and returns its time, rows and bytes read. **Only with "Agents may run queries".** |
| `compare_queries` | Runs a query and a rewrite in turns and says whether the rewrite is faster and returns the same rows. **Only with "Agents may run queries".** |

Without "Agents may run queries", nothing an agent does executes a statement beyond what opening the same
page does: reads of the system tables and `EXPLAIN`. With it, `run_query` and `compare_queries` execute the
`SELECT` the agent wrote on your server, as the source's ClickHouse user, with `readonly = 1` and at most ten
seconds per run. The agent gets timings and row counts back, never the rows.

What an agent cannot do, whatever is ticked:

- **Start a trial.** It can read the plan and propose a setup; you start the trial in Granulee. A trial copies
  data on your server, and that stays a person's decision.
- Apply a trial to the production table, run `OPTIMIZE`, cancel or remove a trial.
- Add, change, scan or remove a data source, or dismiss a recommendation.
- See rows of a table. The row preview of the Query optimizer tab has no tool.
- Reach anything of another user, or anything under `/api`.

## Security

- A token is 32 random bytes. The database holds its SHA-256, so neither a backup nor an admin can read a
  token back.
- A token opens `/mcp` and nothing else: it is no session and does not work on `/api`. The other way round,
  the browser's session cookie does not open `/mcp`, so no web page can call it on your behalf.
- A token works only while MCP access is switched on for its account, the account is active, and it has a
  password of its own. Deactivating a user shuts their tokens out at once (and lets them back in when the
  account is activated again); so does an admin resetting their password, until the user has chosen a new
  one. **Revoke** ends one token for good.
- Every call is made as the token's user. Another user's source or trial reads as "does not exist", exactly
  as in the pages.
- After twenty refused tokens from one address, that address waits a minute, and longer after each further
  one, up to fifteen minutes.
- The token travels in a header on every call. As with the sign-in, use TLS (a reverse proxy in front) as
  soon as the agent is not on the same machine. The proxy has to pass `POST /mcp` and the `Authorization`
  header through; nothing is streamed and no connection is kept open.
- What the agent reads goes to the model behind it: table and column names, the texts of logged queries with
  their literal values, your recommendations and trial results. Switch MCP access on only if that is fine for
  the servers you registered.
- Tool answers contain text that came from elsewhere, such as logged queries and table comments. An agent
  should treat it as data. Granulee gives it no tool that changes anything, so the worst a misled agent can do
  here is read what you can read, and run a read-only `SELECT` if you allowed that.

## When it does not connect

| The agent sees | Why |
| --- | --- |
| `401` | The token is wrong or was revoked, MCP access is switched off, or the account is deactivated or still has a one-time password. All of these answer alike. |
| `429` | Too many refused tokens from this address. The `Retry-After` header says how long to wait. |
| `405` on `GET /mcp` | Expected: the endpoint answers `POST` only and offers no event stream. |
| "Running queries over MCP is switched off" | `run_query` or `compare_queries` without the second tick box. |
