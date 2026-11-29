import { useState } from 'react';
import { api } from '../api/client';
import type { CreatedMcpToken, McpAccess, McpToken } from '../api/types';
import { Button } from '../components/Button';
import { Card } from '../components/Card';
import { CodeBlock } from '../components/CodeBlock';
import { Dialog } from '../components/Dialog';
import { Checkbox, TextInput } from '../components/Form';
import { PageHeader } from '../components/PageHeader';
import { ErrorState, InlineError, Loading } from '../components/States';
import { Status } from '../components/StatusDot';
import { useAction, useApi } from '../hooks/useApi';
import { fmtAgo } from '../lib/format';
import { vars } from '../lib/style';

/** Where an agent connects: the address this page was opened at, which is the one that reaches Granulee from here. */
function endpoint(): string {
  return `${window.location.origin}/mcp`;
}

function claudeCommand(token: string): string {
  return `claude mcp add --transport http granulee ${endpoint()} --header "Authorization: Bearer ${token}"`;
}

function jsonConfig(token: string): string {
  return JSON.stringify({ mcpServers: { granulee: { type: 'http', url: endpoint(), headers: { Authorization: `Bearer ${token}` } } } }, null, 2);
}

function NewTokenDialog({ onClose, onDone }: { onClose: () => void; onDone: (created: CreatedMcpToken) => void }) {
  const [name, setName] = useState('');
  const action = useAction();

  async function submit() {
    if (!name.trim()) return;
    let created: CreatedMcpToken | null = null;
    if (await action.run(async () => void (created = await api.createMcpToken(name.trim()))) && created) onDone(created);
  }

  return (
    <Dialog
      title="Create token"
      onClose={onClose}
      actions={
        <>
          <Button variant="secondary" onClick={onClose}>
            Cancel
          </Button>
          <Button type="submit" form="token-form" busy={action.busy} disabled={!name.trim()}>
            Create token
          </Button>
        </>
      }
    >
      <form
        id="token-form"
        className="stack"
        onSubmit={(e) => {
          e.preventDefault();
          void submit();
        }}
      >
        <TextInput
          label="Name"
          value={name}
          onChange={(e) => setName(e.target.value)}
          maxLength={60}
          autoComplete="off"
          help="What the token is for, such as the agent or the computer that uses it. One token each lets you revoke them one by one."
          required
        />
        <InlineError message={action.error} />
      </form>
    </Dialog>
  );
}

/** The one time a token is on screen. */
function CreatedTokenDialog({ created, enabled, onClose }: { created: CreatedMcpToken; enabled: boolean; onClose: () => void }) {
  return (
    <Dialog title={`Token "${created.info.name}"`} onClose={onClose} wide actions={<Button onClick={onClose}>Done</Button>}>
      <div className="stack">
        <p className="body">Copy the token now. Granulee keeps only a hash of it and cannot show it again.</p>
        <CodeBlock code={created.token} copyLabel="Copy token" />
        <p className="body-sm muted">For Claude Code, run this in the project the agent works in:</p>
        <CodeBlock code={claudeCommand(created.token)} copyLabel="Copy command" />
        <p className="body-sm muted">For other agents, an MCP server entry of this shape (the file and its exact keys depend on the agent):</p>
        <CodeBlock code={jsonConfig(created.token)} copyLabel="Copy configuration" />
        {enabled ? null : <p className="body-sm muted">MCP access is still switched off: the token opens nothing until you switch it on.</p>}
      </div>
    </Dialog>
  );
}

export function McpAccessPage() {
  const { data, error, loading, reload } = useApi(() => api.mcpAccess(), []);
  const [creating, setCreating] = useState(false);
  const [created, setCreated] = useState<CreatedMcpToken | null>(null);
  const [revoking, setRevoking] = useState<McpToken | null>(null);
  const action = useAction();

  async function change(next: Partial<Pick<McpAccess, 'enabled' | 'allowQueries'>>) {
    await action.run(() => api.changeMcpAccess(next));
    await reload(true);
  }

  async function revoke(token: McpToken) {
    await action.run(() => api.revokeMcpToken(token.id));
    setRevoking(null);
    await reload(true);
  }

  return (
    <>
      <PageHeader
        eyebrow="Settings"
        title="MCP access"
        description="Lets a coding agent read your recommendations, trials and the query optimizer over the Model Context Protocol, so it can improve the queries in your code. An agent reaches your data sources and trials only, with a token you create here."
        actions={<Button onClick={() => setCreating(true)}>Create token</Button>}
      />

      {error && !data ? (
        <ErrorState message={error} onRetry={() => void reload()} />
      ) : loading || !data ? (
        <Loading />
      ) : (
        <div className="stack" style={vars({ gap: 24 })}>
          <Card>
            <h2 className="card-title">
              Access <span style={{ marginLeft: 8 }}>{data.enabled ? <Status tone="success">On</Status> : <Status tone="muted">Off</Status>}</span>
            </h2>
            <div className="stack" style={vars({ gap: 12 })}>
              <Checkbox checked={data.enabled} disabled={action.busy} onChange={(enabled) => void change({ enabled })}>
                Agents may connect with my tokens
              </Checkbox>
              <p className="body-sm muted">
                Switching this off shuts every token out at once and keeps them for later. Agents read: data sources and tables, recommendations, usage, trials
                and their results, and the query optimizer. They can plan a trial but never start one, and they change nothing on your ClickHouse servers.
              </p>
              <Checkbox checked={data.allowQueries} disabled={action.busy || !data.enabled} onChange={(allowQueries) => void change({ allowQueries })}>
                Agents may run queries to time them
              </Checkbox>
              <p className="body-sm muted">
                Lets an agent execute a SELECT on your servers, read-only and for ten seconds at most, to measure it and to compare a rewrite with the original.
                It gets timings and row counts back, never the rows. Without this, agents only plan queries with EXPLAIN.
              </p>
              <InlineError message={revoking ? null : action.error} />
            </div>
          </Card>

          <Card>
            <h2 className="card-title">Connect an agent</h2>
            <div className="stack" style={vars({ gap: 12 })}>
              <p className="body-sm muted">
                The MCP endpoint (Streamable HTTP). The agent sends a token as <code>Authorization: Bearer …</code>; creating a token shows the full setup.
              </p>
              <CodeBlock code={endpoint()} copyLabel="Copy address" />
            </div>
          </Card>

          <Card table>
            <table className="g-tbl">
              <thead>
                <tr>
                  <th>Token</th>
                  <th>Created</th>
                  <th>Last used</th>
                  <th className="r">
                    <span className="sr-only">Actions</span>
                  </th>
                </tr>
              </thead>
              <tbody>
                {data.tokens.length === 0 ? (
                  <tr>
                    <td colSpan={4} className="muted">
                      No tokens yet. Create one for each agent or computer.
                    </td>
                  </tr>
                ) : (
                  data.tokens.map((t) => (
                    <tr key={t.id}>
                      <td className="g-strong">{t.name}</td>
                      <td className="nowrap">{fmtAgo(t.createdAt) ?? '–'}</td>
                      <td className="nowrap">{fmtAgo(t.lastUsedAt) ?? 'Never'}</td>
                      <td className="r nowrap">
                        <button type="button" className="g-link" onClick={() => setRevoking(t)}>
                          Revoke
                        </button>
                      </td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </Card>
        </div>
      )}

      {creating ? (
        <NewTokenDialog
          onClose={() => setCreating(false)}
          onDone={(token) => {
            setCreating(false);
            setCreated(token);
            void reload(true);
          }}
        />
      ) : null}

      {created ? <CreatedTokenDialog created={created} enabled={data?.enabled ?? false} onClose={() => setCreated(null)} /> : null}

      {revoking ? (
        <Dialog
          title={`Revoke "${revoking.name}"?`}
          onClose={() => setRevoking(null)}
          actions={
            <>
              <Button variant="secondary" onClick={() => setRevoking(null)}>
                Cancel
              </Button>
              <Button danger busy={action.busy} onClick={() => void revoke(revoking)}>
                Revoke
              </Button>
            </>
          }
        >
          <p className="body">The agent that uses this token is shut out at once. This cannot be undone; a new token has to be set up in the agent.</p>
          <InlineError message={action.error} />
        </Dialog>
      ) : null}
    </>
  );
}
