import { FormEvent, useCallback, useEffect, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { api, canBill, describe, login, logout } from './api';
import './style.css';

type Row = Record<string, any>;

function useData<T>(path: string) {
  const [state, setState] = useState<{ data?: T; error?: string; loading: boolean }>({ loading: true });
  const reload = useCallback(() => {
    setState(s => ({ ...s, loading: true }));
    api<T>(path).then(data => setState({ data, loading: false }), e => setState({ error: describe(e), loading: false }));
  }, [path]);
  useEffect(reload, [reload]);
  return { ...state, reload };
}

function Table({ rows, onPick }: { rows: Row[]; onPick?: (r: Row) => void }) {
  if (!rows.length) return <p className="muted">Nothing here yet.</p>;
  const columns = Object.keys(rows[0]);
  return (
    <div className="scroll"><table>
      <thead><tr>{columns.map(c => <th key={c}>{c}</th>)}{onPick && <th />}</tr></thead>
      <tbody>{rows.map((r, i) => (
        <tr key={i}>{columns.map(c => <td key={c}>{r[c] === null ? '–' : String(r[c])}</td>)}
          {onPick && <td><button onClick={() => onPick(r)}>Open</button></td>}</tr>
      ))}</tbody>
    </table></div>
  );
}

function List({ path, title, onPick }: { path: string; title: string; onPick?: (r: Row) => void }) {
  const { data, error, loading, reload } = useData<Row[]>(path);
  return (
    <section>
      <h2>{title} <button onClick={reload}>Refresh</button></h2>
      {error ? <p className="error">{error}</p> : loading && !data ? <p>Loading…</p> : <Table rows={data ?? []} onPick={onPick} />}
    </section>
  );
}

function Processing() {
  const { data, error } = useData<Row>('/processing');
  return (
    <>
      <section><h2>Processing freshness</h2>
        <p className="muted">Usage accepted but not yet in the aggregate. oldestWaitingSeconds is how long the oldest one has waited.</p>
        {error ? <p className="error">{error}</p> : data ? <Table rows={[data]} /> : <p>Loading…</p>}</section>
      <List path="/aggregates" title="Aggregates" />
    </>
  );
}

function Quota() {
  const customers = useData<Row[]>('/customers');
  const metrics = useData<Row[]>('/metrics');
  const [customer, setCustomer] = useState('');
  const [metric, setMetric] = useState('');
  const [out, setOut] = useState<Row>();
  const [error, setError] = useState('');
  const check = (e: FormEvent) => {
    e.preventDefault();
    setError('');
    setOut(undefined);
    api(`/quotas?customerId=${customer}&metricId=${metric}`).then(setOut, x => setError(describe(x)));
  };
  return (
    <section><h2>Quota status (current month)</h2>
      <form onSubmit={check}>
        <select required value={customer} onChange={e => setCustomer(e.target.value)}><option value="">Customer</option>
          {customers.data?.map(c => <option key={c.id} value={c.id}>{c.name}</option>)}</select>
        <select required value={metric} onChange={e => setMetric(e.target.value)}><option value="">Metric</option>
          {metrics.data?.map(m => <option key={m.id} value={m.id}>{m.code} ({m.unit})</option>)}</select>
        <button>Check</button>
      </form>
      {error && <p className="error">{error}</p>}
      {out && <Table rows={[out]} />}
    </section>
  );
}

function InvoiceDetail({ id, role, back }: { id: string; role: string; back: () => void }) {
  const { data, error, reload } = useData<Row>(`/invoices/${id}`);
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const act = async (action: string, body?: unknown, method = 'POST') => {
    setBusy(true);
    setMessage('');
    try {
      const result = await api(`/invoices/${id}/${action}`, method, body);
      setMessage(action === 'repair-preview' ? `Rebuild would change the aggregate by ${result.difference}.` : `${action} done.`);
    } catch (e) {
      setMessage(describe(e));
    }
    setBusy(false);
    reload();
  };
  if (error) return <section><button onClick={back}>Back</button><p className="error">{error}</p></section>;
  if (!data) return <p>Loading…</p>;
  const inv = data.invoice;
  return (
    <section>
      <button onClick={back}>Back</button>
      <h2>Invoice <span className={`badge ${inv.state}`}>{inv.state}</span></h2>
      <p><b>{inv.currency} {Number(inv.total).toFixed(2)}</b> for {inv.quantity} {inv.unit ?? 'units'}. Period starting {inv.periodStart}.
        Cutoff {inv.cutoff}. Kind {inv.kind}. Draft revision {inv.revision}, source revision {data.comparison.sourceRevision}.</p>
      {inv.roundingMode && <p className="muted">Rounded {inv.roundingMode} to {inv.moneyScale} decimals at {inv.roundingPoint}.
        Tax {inv.currency} {Number(inv.taxTotal).toFixed(2)}. Built from {inv.ledgerEventCount} usage events
        (newest received {inv.ledgerCheckpoint}) and aggregate revision {inv.sourceAggregateRevision}.
        {inv.finalizedAt ? ` Finalized ${inv.finalizedAt}.` : ''}</p>}
      <h3>Ledger vs aggregate vs invoice</h3>
      <Table rows={[{ ledger: data.comparison.ledger, aggregate: data.comparison.aggregate, invoice: data.comparison.invoice }]} />
      <h3>Tier breakdown</h3>
      <Table rows={data.lines} />
      <h3>Revenue Integrity Guard findings</h3>
      <Table rows={data.findings} />
      <h3>Repair history</h3>
      <Table rows={data.repairs} />
      {canBill(role) && inv.state !== 'FINALIZED' && (
        <p>
          <button disabled={busy} onClick={() => act('reconcile')}>Reconcile</button>
          <button disabled={busy} onClick={() => act('repair-preview', undefined, 'GET')}>Preview repair</button>
          <button disabled={busy} onClick={() => { const reason = window.prompt('Reason for repair'); if (reason) act('repair', { reason }); }}>Rebuild aggregate</button>
          <button disabled={busy} onClick={() => act('finalize')}>Finalize</button>
        </p>
      )}
      {canBill(role) && inv.state === 'FINALIZED' && inv.kind === 'ORIGINAL' &&
        <p><button disabled={busy} onClick={() => act('adjustments')}>Bill late usage</button></p>}
      {message && <p role="status">{message}</p>}
    </section>
  );
}

const TABS = ['Invoices', 'Customers', 'Plans', 'Subscriptions', 'Usage', 'Processing', 'Quota', 'Webhooks'] as const;

function App() {
  const [me, setMe] = useState<Row>();
  const [tab, setTab] = useState<(typeof TABS)[number]>('Invoices');
  const [invoice, setInvoice] = useState<string>();
  const [error, setError] = useState('');

  const signIn = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const f = new FormData(e.currentTarget);
    try {
      await login(String(f.get('tenant')), String(f.get('email')), String(f.get('password')));
      setMe(await api('/auth/me'));
      setError('');
    } catch (x) {
      setError(describe(x));
    }
  };

  if (!me) {
    return (
      <main className="login"><h1>MeterMind</h1>
        <form onSubmit={signIn}>
          <input name="tenant" placeholder="Tenant" required />
          <input name="email" type="email" placeholder="Email" required />
          <input name="password" type="password" placeholder="Password" required />
          <button>Sign in</button>
        </form>
        {error && <p className="error">{error}</p>}
      </main>
    );
  }
  return (
    <main>
      <header><h1>MeterMind</h1><span>{me.tenant} · {me.email} · {me.role}</span>
        <button onClick={() => logout().finally(() => { setMe(undefined); setInvoice(undefined); })}>Sign out</button></header>
      <nav>{TABS.filter(t => t !== 'Webhooks' || canBill(me.role)).map(t => <button key={t} aria-current={t === tab} onClick={() => { setTab(t); setInvoice(undefined); }}>{t}</button>)}</nav>
      {tab === 'Invoices' && (invoice ? <InvoiceDetail id={invoice} role={me.role} back={() => setInvoice(undefined)} />
        : <List path="/invoices" title="Invoices" onPick={r => setInvoice(r.id)} />)}
      {tab === 'Customers' && <List path="/customers" title="Customers" />}
      {tab === 'Plans' && <><List path="/plans" title="Plan versions" /><List path="/metrics" title="Metrics and units" /></>}
      {tab === 'Subscriptions' && <List path="/subscriptions" title="Subscriptions" />}
      {tab === 'Usage' && <List path="/usage-events" title="Usage history" />}
      {tab === 'Processing' && <Processing />}
      {tab === 'Quota' && <Quota />}
      {tab === 'Webhooks' && canBill(me.role) && <List path="/webhooks/deliveries" title="Webhook deliveries" />}
    </main>
  );
}

createRoot(document.getElementById('root')!).render(<App />);
