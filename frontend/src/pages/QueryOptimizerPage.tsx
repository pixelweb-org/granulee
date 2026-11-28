import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { Link, useParams } from 'react-router-dom';
import { api } from '../api/client';
import type { OptimizerQuery, PartRows, PartRun, QueryAdvice, QueryComparison, QueryExplain, QueryPart } from '../api/types';
import { Button, Choice } from '../components/Button';
import { Card } from '../components/Card';
import { CopyButton } from '../components/CodeBlock';
import { PageHeader } from '../components/PageHeader';
import { PlanDetail } from '../components/PlanSteps';
import { EmptyState, ErrorState, Loading } from '../components/States';
import { TableHeader } from '../components/TableHeader';
import { useApi } from '../hooks/useApi';
import { fmtBytes, fmtInt, fmtMs, fmtRows, median } from '../lib/format';
import { routes } from '../lib/routes';
import { useSources } from '../state/sources';
import { vars } from '../lib/style';

type Sort = 'time' | 'runs' | 'rows' | 'hints';
const SORTS: Record<Sort, { label: string; by: (q: OptimizerQuery) => number }> = {
  time: { label: 'Total time', by: (q) => q.totalMs },
  runs: { label: 'Runs', by: (q) => q.count },
  rows: { label: 'Rows read', by: (q) => q.avgReadRows * q.count },
  hints: { label: 'Number of hints', by: (q) => q.advice.length },
};

const KIND: Record<QueryPart['kind'], { label: string; color: string }> = {
  query: { label: 'Query', color: 'var(--cinza-escuro)' },
  subquery: { label: 'Subquery', color: 'var(--chart-2)' },
  join: { label: 'Join', color: 'var(--chart-6)' },
  group: { label: 'Group by', color: 'var(--chart-5)' },
  filter: { label: 'Filter', color: 'var(--cinza-texto)' },
};

const SEVERITY: Record<QueryAdvice['severity'], { label: string; color: string }> = {
  2: { label: 'Look at this first', color: 'var(--erro)' },
  1: { label: 'Worth a look', color: 'var(--laranja-texto)' },
};

/** What was asked of the server for one part of one query, and what it answered. */
interface PartState {
  sql?: string; // the text as edited; absent while it is the logged one
  editing?: boolean;
  running?: boolean;
  run?: PartRun;
  explaining?: boolean;
  plan?: QueryExplain;
  loadingRows?: boolean;
  rows?: PartRows;
  failed?: string;
}

/** The queries that together took 80% of the time, costliest first; at least one. */
function topQueries(queries: OptimizerQuery[], totalMs: number): Set<string> {
  const top = new Set<string>();
  let sum = 0;
  for (const q of [...queries].sort((a, b) => b.totalMs - a.totalMs)) {
    if (top.size > 0 && sum >= totalMs * 0.8) break;
    top.add(q.hash);
    sum += q.totalMs;
  }
  return top;
}

function Chip({ kind }: { kind: QueryPart['kind'] }) {
  return (
    <span className="eyebrow qo-chip" style={{ background: KIND[kind].color }}>
      {KIND[kind].label}
    </span>
  );
}

function Fact({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div>
      <dt className="eyebrow">{label}</dt>
      <dd className="strong">{children}</dd>
    </div>
  );
}

/** What a comparison measured, worded by the rule the trials use: clear only when the runs do not overlap. */
function ComparisonLine({ c }: { c: QueryComparison }) {
  if (c.error) return <p className="body-sm g-wrap">{c.error}</p>;
  const a = median(c.originalMs);
  const b = median(c.rewriteMs);
  const speed =
    c.verdict === 'faster'
      ? 'clearly faster: no run of the rewrite took as long as a run of the original'
      : c.verdict === 'slower'
        ? 'clearly slower: every run of the rewrite took longer than every run of the original'
        : 'no clear difference: the runs overlap';
  const result =
    c.sameResult === true
      ? `same ${fmtInt(c.rewriteRows ?? c.originalRows)} ${c.rewriteRows === 1 ? 'row' : 'rows'}`
      : c.sameResult === false
        ? 'the results differ, so check the rewrite before you use it (rows that tie in an ORDER BY before a LIMIT can differ from run to run)'
        : 'the results could not be compared';
  const good = c.verdict === 'faster' && c.sameResult !== false;
  return (
    <p className="body-sm g-num row" style={{ alignItems: 'baseline', flexWrap: 'nowrap' }}>
      <span aria-hidden="true" className="qo-dot" style={{ background: good ? 'var(--verde)' : c.sameResult === false ? 'var(--erro)' : 'var(--laranja-texto)' }} />
      <span>
        Original {fmtMs(a)} → rewrite {fmtMs(b)}, median of {c.rewriteMs.length} runs each on the same values · {speed} · {result}
      </span>
    </p>
  );
}

export function QueryOptimizerPage() {
  const { sourceId = '', database = '', table = '' } = useParams();
  const { select } = useSources();
  useEffect(() => select(sourceId), [select, sourceId]);
  const at = [sourceId, database, table] as const;
  const { data: t, error: tableError, reload: reloadTable } = useApi(() => api.table(...at), [...at]);
  const { data, error, reload } = useApi(() => api.tableQueries(...at), [...at]);

  const [scope, setScope] = useState<'top' | 'all'>('top');
  const [sort, setSort] = useState<Sort>('time');
  const [picked, setPicked] = useState<string | null>(null);
  const [partKey, setPartKey] = useState('root');
  const [parts, setParts] = useState<Record<string, PartState>>({});
  const [compared, setCompared] = useState<Record<string, { busy: boolean; result?: QueryComparison }>>({});
  const [runningAll, setRunningAll] = useState(false);

  const top = useMemo(() => topQueries(data?.queries ?? [], data?.totalMs ?? 0), [data]);
  const listed = useMemo(() => {
    const all = data?.queries ?? [];
    return [...(scope === 'top' ? all.filter((q) => top.has(q.hash)) : all)].sort((a, b) => SORTS[sort].by(b) - SORTS[sort].by(a));
  }, [data, scope, sort, top]);

  const failed = tableError ?? error;
  if (failed && (!t || !data)) {
    return (
      <>
        <PageHeader eyebrow={<Link to={routes.table(...at)}>{database}.{table}</Link>} title="Query optimizer" />
        <ErrorState
          message={failed}
          onRetry={() => {
            void reloadTable();
            void reload();
          }}
        />
      </>
    );
  }
  if (!t || !data) return <Loading label="Reading the query log and planning each query…" />;

  const header = (
    <TableHeader t={t} active="optimizer" description="The queries that cost this table the most time, taken apart. Run a part by itself to see where the time goes, and try a rewrite next to the original." />
  );
  if (!data.available || data.queries.length === 0) {
    return (
      <>
        {header}
        <EmptyState title={data.available ? 'No queries to look at' : 'The query log cannot be read'}>{data.message}</EmptyState>
      </>
    );
  }

  const cur = data.queries.find((q) => q.hash === picked) ?? listed[0] ?? data.queries[0];
  const part = cur.parts.find((p) => p.key === partKey) ?? cur.parts[0];
  const id = (key: string) => `${cur.hash}/${key}`;
  const state = parts[id(part.key)] ?? {};
  const sqlOf = (p: QueryPart) => parts[id(p.key)]?.sql ?? p.sql;
  const patch = (key: string, change: Partial<PartState>) => setParts((all) => ({ ...all, [key]: { ...all[key], ...change } }));
  const message = (err: unknown) => (err instanceof Error ? err.message : String(err));

  const run = async (p: QueryPart) => {
    const key = id(p.key);
    patch(key, { running: true, failed: undefined });
    try {
      patch(key, { running: false, run: await api.runPart(...at, sqlOf(p), cur.database), rows: undefined });
    } catch (err) {
      patch(key, { running: false, failed: message(err) });
    }
  };
  const explain = async (p: QueryPart) => {
    const key = id(p.key);
    patch(key, { explaining: true, failed: undefined });
    try {
      patch(key, { explaining: false, plan: await api.explainPart(...at, sqlOf(p), cur.database) });
    } catch (err) {
      patch(key, { explaining: false, failed: message(err) });
    }
  };
  const showRows = async (p: QueryPart) => {
    const key = id(p.key);
    patch(key, { loadingRows: true, failed: undefined });
    try {
      patch(key, { loadingRows: false, rows: await api.partRows(...at, sqlOf(p), cur.database) });
    } catch (err) {
      patch(key, { loadingRows: false, failed: message(err) });
    }
  };
  const runAll = async () => {
    setRunningAll(true);
    for (const p of cur.parts.filter((x) => x.runnable)) await run(p);
    setRunningAll(false);
  };
  const compare = async (a: QueryAdvice, n: number) => {
    const key = id(`advice${n}`);
    setCompared((all) => ({ ...all, [key]: { busy: true } }));
    let result: QueryComparison;
    try {
      result = await api.compareQueries(...at, cur.sql, a.rewrite ?? '', cur.database);
    } catch (err) {
      result = { originalMs: [], rewriteMs: [], originalRows: null, rewriteRows: null, sameResult: null, verdict: 'unclear', error: message(err) };
    }
    setCompared((all) => ({ ...all, [key]: { busy: false, result } }));
  };

  // A part's bar is its share of the full query's time: of its measured run where there is one, else of the logged median.
  const fullMs = parts[id('root')]?.run?.ms ?? cur.medianMs;
  const hinted = new Set(cur.advice.map((a) => a.part));
  const measured = cur.parts.some((p) => parts[id(p.key)]?.run?.ms != null);

  return (
    <>
      {header}
      <div className="qo">
        <section className="qo__list stack" style={vars({ gap: 12 })} aria-label="Queries on this table">
          <div className="row" style={{ justifyContent: 'space-between' }}>
            <h2 className="subhead">Queries</h2>
            <div className="row" role="group" aria-label="Which queries to list">
              <Choice pressed={scope === 'top'} onClick={() => setScope('top')}>
                Top queries
              </Choice>
              <Choice pressed={scope === 'all'} onClick={() => setScope('all')}>
                All {fmtInt(data.queries.length)}
              </Choice>
            </div>
          </div>
          <div className="cc-field">
            <label htmlFor="qo-sort" className="cc-field__label">
              Sort by
            </label>
            <select id="qo-sort" className="g-select g-select--sm" value={sort} onChange={(e) => setSort(e.target.value as Sort)}>
              {(Object.keys(SORTS) as Sort[]).map((s) => (
                <option key={s} value={s}>
                  {SORTS[s].label}
                </option>
              ))}
            </select>
          </div>
          <Card className="qo-rows" style={{ padding: '4px 0' }}>
            {listed.map((q) => (
              <button
                key={q.hash}
                type="button"
                className="g-rowbtn qo-query"
                aria-pressed={q.hash === cur.hash}
                onClick={() => {
                  setPicked(q.hash);
                  setPartKey('root');
                }}
              >
                <span>
                  <span className="g-count g-num">{q.label}</span>
                  <span className="g-num qo-small muted">
                    {fmtInt(q.count)} {q.count === 1 ? 'run' : 'runs'} · median {fmtMs(q.medianMs)}
                  </span>
                  <span className="qo-small" style={{ marginLeft: 'auto', fontWeight: 700, whiteSpace: 'nowrap' }}>
                    {q.advice.length === 0 ? 'no hints' : `${q.advice.length} ${q.advice.length === 1 ? 'hint' : 'hints'}`}
                  </span>
                </span>
                <span className="g-sql g-sql--clamp" style={{ display: '-webkit-box' }}>
                  {q.normalized}
                </span>
                <span>
                  <span className="g-track">
                    <span aria-hidden="true" className="g-fill" style={{ display: 'block', width: `${Math.max(data.totalMs > 0 ? (q.totalMs / data.totalMs) * 100 : 0, 1)}%` }} />
                  </span>
                  <span className="g-num qo-small" style={{ width: 130, textAlign: 'right' }}>
                    {fmtMs(q.totalMs)} total
                  </span>
                </span>
              </button>
            ))}
          </Card>
          <p className="caption muted">
            {scope === 'top'
              ? `Top queries: the ${fmtInt(listed.length)} that take 80% of the query time.`
              : data.shapes > data.queries.length
                ? `The ${fmtInt(data.queries.length)} costliest of ${fmtInt(data.shapes)} query shapes.`
                : `All ${fmtInt(data.queries.length)} query shapes.`}{' '}
            From the last {data.windowDays} days of system.query_log, literals replaced by ?. The bar is each query's share of the total query time.
          </p>
        </section>

        <div className="qo__main stack" style={vars({ gap: 24 })}>
          <Card className="stack">
            <div className="row" style={{ justifyContent: 'space-between', alignItems: 'flex-end', gap: '12px 40px' }}>
              <dl className="facts">
                <Fact label="Runs">{fmtInt(cur.count)}</Fact>
                <Fact label="Median">{fmtMs(cur.medianMs)}</Fact>
                <Fact label="p95">{fmtMs(cur.p95Ms)}</Fact>
                <Fact label="Rows read">{fmtRows(cur.avgReadRows)}</Fact>
                <Fact label="Rows returned">{fmtRows(cur.avgResultRows)}</Fact>
                <Fact label="Total time">{fmtMs(cur.totalMs)}</Fact>
                {cur.granulesRead != null && cur.granulesTotal != null ? (
                  <Fact label="Granules of this table">
                    {fmtInt(cur.granulesRead)} of {fmtInt(cur.granulesTotal)}
                  </Fact>
                ) : null}
              </dl>
              <CopyButton text={cur.sql}>Copy query</CopyButton>
            </div>
            <div className="facts-row" style={{ alignItems: 'baseline', justifyContent: 'flex-start' }}>
              <span className="eyebrow">Values of the latest run</span>
              <span className="g-mono g-wrap" style={{ flex: '1 1 300px' }}>
                {cur.values.length ? cur.values.join(' · ') : 'none'}
              </span>
            </div>
          </Card>

          <section className="qo__split">
            <div className="qo__tree stack" style={vars({ gap: 12 })}>
              <div className="row" style={{ justifyContent: 'space-between' }}>
                <h2 className="subhead">Parts of the query</h2>
                <Button variant="secondary" small busy={runningAll} onClick={() => void runAll()}>
                  {runningAll ? 'Running…' : 'Run every part'}
                </Button>
              </div>
              <Card className="qo-rows" style={{ padding: '4px 0' }}>
                {cur.parts.map((p) => {
                  const r = parts[id(p.key)];
                  const ms = r?.run?.ms ?? null;
                  return (
                    <button key={p.key} type="button" className="g-rowbtn qo-node" aria-pressed={p.key === part.key} onClick={() => setPartKey(p.key)}>
                      {p.level > 0 ? <span aria-hidden="true" className="qo-node__indent" style={{ width: p.level * 20 }} /> : null}
                      <span className="stack" style={{ flex: 1, ...vars({ gap: 2 }) }}>
                        <span className="row">
                          <Chip kind={p.kind} />
                          <span className="g-wrap" style={{ fontWeight: 700 }}>
                            {p.title}
                          </span>
                          {hinted.has(p.key) ? (
                            <span className="qo-small" style={{ fontWeight: 700 }}>
                              hint
                            </span>
                          ) : null}
                        </span>
                        {p.note || r?.run ? (
                          <span className="g-num qo-small muted g-wrap">
                            {r?.run?.error
                              ? 'did not run'
                              : r?.run
                                ? `${fmtRows(r.run.readRows)} rows read → ${fmtRows(r.run.resultRows)} returned`
                                : p.note}
                          </span>
                        ) : null}
                      </span>
                      {p.runnable ? (
                        <span className="qo-node__time">
                          <span className="g-track">
                            {ms != null && fullMs > 0 ? <span aria-hidden="true" className="g-fill" style={{ display: 'block', width: `${Math.min(100, (ms / fullMs) * 100)}%` }} /> : null}
                          </span>
                          <span className="g-num qo-small" style={{ width: 56, textAlign: 'right' }}>
                            {r?.running ? '…' : ms != null ? fmtMs(ms) : ''}
                          </span>
                        </span>
                      ) : null}
                    </button>
                  );
                })}
              </Card>
              <p className="caption muted">
                Indented parts sit inside the part above.{' '}
                {measured
                  ? 'The bar is the time a part took when it was run by itself here, as a share of the full query. Parts run in parallel inside the full query, so the shares need not add up.'
                  : 'Run a part, or every part, to see how long each takes by itself.'}
              </p>
            </div>

            <Card className="qo__part stack" aria-live="polite">
              <div className="row">
                <Chip kind={part.kind} />
                <span className="g-wrap" style={{ fontSize: '1.125rem', fontWeight: 700 }}>
                  {part.title}
                </span>
              </div>
              {state.editing ? (
                <textarea
                  className="cc-field__input qo-edit"
                  aria-label="The query to run"
                  spellCheck={false}
                  value={sqlOf(part)}
                  onChange={(e) => patch(id(part.key), { sql: e.target.value })}
                />
              ) : (
                <pre className="g-code">{sqlOf(part)}</pre>
              )}
              {part.runnable ? (
                <div className="row">
                  <Button busy={state.running} onClick={() => void run(part)}>
                    {state.running ? 'Running…' : 'Run this part'}
                  </Button>
                  <Button variant="dark" busy={state.explaining} onClick={() => void explain(part)}>
                    {state.explaining ? 'Planning…' : 'Explain this part'}
                  </Button>
                  <Button variant="secondary" onClick={() => patch(id(part.key), { editing: !state.editing })}>
                    {state.editing ? 'Done editing' : 'Edit values'}
                  </Button>
                  {state.sql != null && state.sql !== part.sql ? (
                    <Button variant="link" onClick={() => patch(id(part.key), { sql: undefined, editing: false })}>
                      Back to the logged text
                    </Button>
                  ) : null}
                  <CopyButton text={sqlOf(part)}>Copy</CopyButton>
                </div>
              ) : (
                <p className="body-sm muted">This part cannot run by itself. Select the subquery or the full query it belongs to.</p>
              )}
              {state.failed ? <p className="body-sm g-wrap">{state.failed}</p> : null}
              {part.runnable && state.run ? (
                <div className="stack" style={{ paddingTop: 16, borderTop: '1px solid var(--cinza-claro)', ...vars({ gap: 8 }) }}>
                  <span className="eyebrow">Result of the run</span>
                  {state.run.error ? (
                    <p className="body-sm g-wrap">Did not run: {state.run.error}</p>
                  ) : (
                    <>
                      <dl className="facts">
                        <Fact label="Rows returned">{fmtInt(state.run.resultRows)}</Fact>
                        <Fact label="Time">{fmtMs(state.run.ms)}</Fact>
                        <Fact label="Rows read">{fmtRows(state.run.readRows)}</Fact>
                        <Fact label="Data read">{fmtBytes(state.run.readBytes)}</Fact>
                        {state.run.memoryBytes != null ? <Fact label="Peak memory">{fmtBytes(state.run.memoryBytes)}</Fact> : null}
                      </dl>
                      {state.rows ? null : (
                        <Button variant="link" busy={state.loadingRows} style={{ alignSelf: 'flex-start' }} onClick={() => void showRows(part)}>
                          {state.loadingRows ? 'Loading…' : 'Show the first 100 rows'}
                        </Button>
                      )}
                    </>
                  )}
                  {state.rows?.error ? <p className="body-sm g-wrap">{state.rows.error}</p> : null}
                  {state.rows && !state.rows.error ? (
                    state.rows.rows.length === 0 ? (
                      <p className="body-sm muted">The part returns no rows.</p>
                    ) : (
                      <div className="qo-result">
                        <table className="g-tbl">
                          <thead>
                            <tr>
                              {state.rows.columns.map((c) => (
                                <th key={c}>{c}</th>
                              ))}
                            </tr>
                          </thead>
                          <tbody>
                            {state.rows.rows.map((row, i) => (
                              <tr key={i}>
                                {row.map((v, j) => (
                                  <td key={j} className="g-mono">
                                    {v ?? <span className="muted">NULL</span>}
                                  </td>
                                ))}
                              </tr>
                            ))}
                          </tbody>
                        </table>
                      </div>
                    )
                  ) : null}
                </div>
              ) : null}
              {part.runnable && state.plan ? (
                <div className="stack g-plan" style={{ paddingTop: 16, borderTop: '1px solid var(--cinza-claro)', ...vars({ gap: 8 }) }}>
                  <span className="eyebrow">EXPLAIN indexes = 1, every table this part reads</span>
                  <PlanDetail plan={state.plan} />
                </div>
              ) : null}
              <p className="caption muted">
                Runs on the server as {data.user} with readonly = 1 and max_execution_time = 10 s. A run reads table data like any query; rows are shown up to 100.
              </p>
            </Card>
          </section>

          <section className="stack" style={vars({ gap: 12 })}>
            <h2 className="subhead">
              Advice for {cur.label}
              {cur.advice.length ? ` (${cur.advice.length})` : ''}
            </h2>
            {cur.advice.length === 0 ? (
              <Card>
                <p className="body">
                  None of the patterns Granulee checks for shows up in this query
                  {cur.granulesRead != null && cur.granulesTotal != null && cur.granulesTotal > 0
                    ? `, and it reads ${fmtInt(cur.granulesRead)} of the table's ${fmtInt(cur.granulesTotal)} granules.`
                    : '.'}
                </p>
              </Card>
            ) : null}
            {cur.advice.map((a, n) => {
              const target = cur.parts.find((p) => p.key === a.part);
              const c = compared[id(`advice${n}`)];
              return (
                <Card as="article" key={`${a.rule}/${a.part}`} className={`qo-advice${a.part === part.key ? ' is-shown' : ''}`}>
                  <div className="stack" style={vars({ gap: 8 })}>
                    <span className="caption row" style={vars({ gap: 6 })}>
                      <span aria-hidden="true" className="qo-dot" style={{ background: SEVERITY[a.severity].color }} />
                      {SEVERITY[a.severity].label}
                    </span>
                    <h3 style={{ fontSize: '1.125rem', lineHeight: 1.35, fontWeight: 700 }}>{a.title}</h3>
                    <p className="body-sm muted g-wrap">{a.text}</p>
                    {target ? (
                      <Button variant="link" style={{ alignSelf: 'flex-start' }} onClick={() => setPartKey(a.part)}>
                        Show the part: {target.title}
                      </Button>
                    ) : null}
                    {a.rule === 'filter-reads-all' ? (
                      <Link className="g-act body-sm" to={routes.indexes(...at)}>
                        Open Indexes &amp; projections
                      </Link>
                    ) : null}
                    {a.rule === 'generic-search' ? (
                      <Link className="g-act body-sm" to={routes.recommendations(...at)}>
                        Open the recommendations
                      </Link>
                    ) : null}
                  </div>
                  {a.rewrite ? (
                    <div className="stack" style={vars({ gap: 8 })}>
                      <span className="eyebrow">Suggested rewrite</span>
                      <pre className="g-code">{a.rewrite}</pre>
                      <div className="row">
                        {a.runnable ? (
                          <Button variant="secondary" small busy={c?.busy} onClick={() => void compare(a, n)}>
                            {c?.busy ? 'Running both…' : 'Run both and compare'}
                          </Button>
                        ) : null}
                        <CopyButton text={a.rewrite}>Copy</CopyButton>
                      </div>
                      {c?.result ? <ComparisonLine c={c.result} /> : null}
                    </div>
                  ) : null}
                </Card>
              );
            })}
          </section>
        </div>
      </div>
    </>
  );
}
