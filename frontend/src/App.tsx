import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { AcceptedRecords } from './AcceptedRecords';
import { api, SignedOut } from './api';

type Result = {
  received: number;
  created: number;
  updated: number;
  unchanged: number;
  rejected: number;
};
type Receipt = { id: string; completedAt: string; result: Result };
type History = { receipts: Receipt[]; hasMore: boolean };
type FailedAttempt = { id: string; status: string; failedAt: string; errorCode: string; guidance: string };
type FailedHistory = { attempts: FailedAttempt[]; hasMore: boolean };
type RetryHistory = { retryOf: Receipt | null; retries: Receipt[]; hasMore: boolean };
type RejectedRow = { rowNumber: number; field: string; reason: string };
type RejectionPage = { rows: RejectedRow[]; hasMore: boolean };
function Counts({ result }: { result: Result }) {
  return (
    <dl className="counts">
      {Object.entries(result).map(([name, value]) => (
        <div key={name}>
          <dt>{name}</dt>
          <dd>{value}</dd>
        </div>
      ))}
    </dl>
  );
}

export function App() {
  const [user, setUser] = useState<string | null>(null);
  const [starting, setStarting] = useState(true);
  const [view, setView] = useState<'imports' | 'records'>('imports');
  const [file, setFile] = useState<File | null>(null);
  const fileInput = useRef<HTMLInputElement>(null);
  const [retryTarget, setRetryTarget] = useState<Receipt | null>(null);
  const [retryHistory, setRetryHistory] = useState<RetryHistory | null>(null);
  const [retryOffset, setRetryOffset] = useState(0);
  const [retryHistoryError, setRetryHistoryError] = useState(false);
  const [history, setHistory] = useState<History>({
    receipts: [],
    hasMore: false,
  });
  const [offset, setOffset] = useState(0);
  const [failedHistory, setFailedHistory] = useState<FailedHistory>({ attempts: [], hasMore: false });
  const [failedOffset, setFailedOffset] = useState(0);
  const [failedHistoryLoading, setFailedHistoryLoading] = useState(false);
  const [failedHistoryError, setFailedHistoryError] = useState('');
  const failedHistoryRequest = useRef(0);
  const [receipt, setReceipt] = useState<Receipt | null>(null);
  const receiptHeading = useRef<HTMLHeadingElement>(null);
  const [receiptFocusRequest, setReceiptFocusRequest] = useState(0);
  useEffect(() => {
    if (receiptFocusRequest === 0) return;
    receiptHeading.current?.focus({ preventScroll: true });
    receiptHeading.current?.scrollIntoView?.({ block: 'start' });
  }, [receiptFocusRequest]);
  const [rejections, setRejections] = useState<RejectionPage | null>(null);
  const [rejectionCursor, setRejectionCursor] = useState(0);
  const [busy, setBusy] = useState(false);
  const [loadingHistory, setLoadingHistory] = useState(false);
  const [error, setError] = useState('');

  const resetUpload = useCallback((target: Receipt | null) => {
    setFile(null);
    setRetryTarget(target);
    if (fileInput.current) fileInput.current.value = '';
  }, []);

  const failure = useCallback((error: unknown) => {
    if (error instanceof SignedOut) {
      setUser(null);
      setView('imports');
      resetUpload(null);
      setRetryHistory(null);
      setReceipt(null);
      setRejections(null);
      setHistory({ receipts: [], hasMore: false });
      setFailedHistory({ attempts: [], hasMore: false });
      failedHistoryRequest.current++;
      setFailedHistoryLoading(false);
      setFailedOffset(0);
      setFailedHistoryError('');
    }
    setError(
      error instanceof Error
        ? error.message
        : 'Connection failed. Please try again.',
    );
  }, [resetUpload]);
  async function loadHistory(nextOffset: number) {
    setLoadingHistory(true);
    try {
      const page = await api<History>(`/api/imports?offset=${nextOffset}`);
      setHistory(page);
      setOffset(nextOffset);
    } catch (error) {
      failure(error);
    } finally {
      setLoadingHistory(false);
    }
  }
  async function loadFailedHistory(nextOffset: number) {
    const request = ++failedHistoryRequest.current;
    setFailedHistoryLoading(true);
    setFailedHistoryError('');
    try {
      const page = await api<FailedHistory>(`/api/imports/failed-attempts?offset=${nextOffset}`);
      if (request !== failedHistoryRequest.current) return;
      setFailedHistory(page);
      setFailedOffset(nextOffset);
    } catch (error) {
      if (request !== failedHistoryRequest.current) return;
      if (error instanceof SignedOut) failure(error);
      else setFailedHistoryError(error instanceof Error ? error.message : 'Could not load failed attempts.');
    } finally {
      if (request === failedHistoryRequest.current) setFailedHistoryLoading(false);
    }
  }

  useEffect(() => {
    api<{ username: string }>('/api/session')
      .then(async (session) => {
        setUser(session.username);
        await loadHistory(0);
        await loadFailedHistory(0);
      })
      .catch((error) => {
        if (!(error instanceof SignedOut)) failure(error);
      })
      .finally(() => setStarting(false));
  }, []);

  async function upload(event: FormEvent) {
    event.preventDefault();
    if (!file || busy) return;
    setBusy(true);
    setError('');
    setReceipt(null);
    setRetryHistory(null);
    setRejections(null);
    setRejectionCursor(0);
    try {
      const csrf = await api<{ headerName: string; token: string }>(
        '/api/csrf',
      );
      const body = new FormData();
      body.append('file', file);
      if (retryTarget) body.append('retryOf', retryTarget.id);
      // Do not set Content-Type: the browser supplies the multipart boundary.
      const response = await fetch('/api/imports', {
        method: 'POST',
        credentials: 'same-origin',
        body,
        headers: { [csrf.headerName]: csrf.token },
      });
      if (response.status === 401)
        throw new SignedOut('Your session ended. Please sign in again.');
      if (!response.ok) {
        const data = response.headers
          .get('content-type')
          ?.includes('application/json')
          ? await response.json()
          : null;
          if (data?.code === 'INVALID_CSV_HEADERS') void loadFailedHistory(0);
        throw new Error(
          data?.message || 'Upload failed. Refresh the page and try again.',
        );
      }
      // An accepted POST should not leave the file or retry target armed.
      resetUpload(null);
      const location = response.headers.get('Location');
      if (!location?.startsWith('/api/imports/'))
        throw new Error(
          'Upload completed but its receipt link is missing. Refresh history.',
        );
      const completed = await api<Receipt>(location);
      await showReceipt(completed);
      await loadHistory(0);
    } catch (error) {
      failure(error);
    } finally {
      setBusy(false);
    }
  }
  async function signOut() {
    setBusy(true);
    setError('');
    try {
      const csrf = await api<{ headerName: string; token: string }>(
        '/api/csrf',
      );
      const response = await fetch('/logout', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { [csrf.headerName]: csrf.token },
      });
      if (!response.ok) throw new Error('Sign out failed. Please try again.');
      setUser(null);
      setView('imports');
      resetUpload(null);
      setRetryHistory(null);
      setReceipt(null);
      setRejections(null);
      setHistory({ receipts: [], hasMore: false });
      failedHistoryRequest.current++;
      setFailedHistory({ attempts: [], hasMore: false });
      setFailedOffset(0);
      setFailedHistoryLoading(false);
      setFailedHistoryError('');
    } catch (error) {
      failure(error);
    } finally {
      setBusy(false);
    }
  }
  async function readRejections(id: string, cursor: number) {
    const page = await api<RejectionPage>(`/api/imports/${id}/rejections?afterRow=${cursor}`);
    setRejections(page);
    setRejectionCursor(cursor);
  }
  async function changeRejectionPage(id: string, cursor: number) {
    setBusy(true);
    setError('');
    try {
      await readRejections(id, cursor);
    } catch (error) {
      failure(error);
    } finally {
      setBusy(false);
    }
  }
  async function loadRetryHistory(id: string, pageOffset: number) {
    setRetryHistoryError(false);
    try {
      const data = await api<RetryHistory>(`/api/imports/${id}/retries?offset=${pageOffset}`);
      setRetryHistory(data);
      setRetryOffset(pageOffset);
    } catch (error) {
      if (error instanceof SignedOut) throw error;
      setRetryHistoryError(true);
    }
  }

  async function changeRetryPage(id: string, pageOffset: number) {
    setBusy(true);
    try {
      await loadRetryHistory(id, pageOffset);
    } catch (error) {
      failure(error);
    } finally {
      setBusy(false);
    }
  }

  async function showReceipt(selected: Receipt) {
    setReceipt(selected);
    setRejections(null);
    setRejectionCursor(0);
    setRetryHistory(null);
    setRetryOffset(0);
    setRetryHistoryError(false);
    try {
      if (selected.result.rejected > 0) await readRejections(selected.id, 0);
    } catch (error) {
      if (error instanceof SignedOut) throw error;
      failure(error);
    }
    await loadRetryHistory(selected.id, 0);
  }

  async function viewReceipt(id: string) {
    setError('');
    setBusy(true);
    try {
      await showReceipt(await api<Receipt>(`/api/imports/${id}`));
      setReceiptFocusRequest((request) => request + 1);
    } catch (error) {
      failure(error);
    } finally {
      setBusy(false);
    }
  }

  const priorReceipt = retryHistory?.retryOf;

  return (
    <main>
      <header>
        <p className="eyebrow">MEADOWLINE / LOCAL DEMO</p>
        <h1>Program imports</h1>
        <p>
          Upload synthetic conservation records and revisit completed import
          receipts.
        </p>
      </header>
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {starting ? (
        <p role="status">Checking session…</p>
      ) : !user ? (
        <section>
          <h2>Sign in to continue</h2>
          <p>
            This local demo uses one shared demo account. It contains synthetic
            data only.
          </p>
          <a className="button" href="/login">
            Sign in
          </a>
        </section>
      ) : (
        <>
          <div className="session">
            <span>Signed in as {user}</span>
            <button disabled={busy} onClick={signOut}>
              Sign out
            </button>
          </div>
          <nav className="workspace-nav" aria-label="Meadowline views">
            <button disabled={busy} aria-pressed={view === 'imports'} onClick={() => setView('imports')}>
              Imports
            </button>
            <button disabled={busy} aria-pressed={view === 'records'} onClick={() => setView('records')}>
              Accepted Records
            </button>
          </nav>
          {view === 'records' && <AcceptedRecords onSignedOut={failure} />}
          <div hidden={view !== 'imports'}>
          <section>
            <h2>Upload a CSV</h2>
            <p>
              All five required columns, in any order: source_id, region_code,
              status, area_hectares, source_updated_at.
            </p>
            {retryTarget && (
              <div className="retry-target">
                <p>Retrying receipt <span className="id">{retryTarget.id}</span>.</p>
                <p>Choose the corrected CSV. This links the uploads but does not mark individual rows resolved.</p>
                <button type="button" disabled={busy} onClick={() => resetUpload(null)}>
                  Cancel retry
                </button>
              </div>
            )}
            <form onSubmit={upload}>
              <label htmlFor="csv">CSV file</label>
              <input
                id="csv"
                ref={fileInput}
                type="file"
                accept=".csv,text/csv"
                disabled={busy}
                onChange={(event) => setFile(event.target.files?.[0] || null)}
              />
              <button disabled={!file || busy || loadingHistory} type="submit">
                {busy ? 'Working…' : 'Upload CSV'}
              </button>
            </form>
            {busy && <p role="status">Working on your request…</p>}
          </section>
          {receipt && (
            <section aria-label="Receipt detail">
              <h2 ref={receiptHeading} tabIndex={-1}>Completed import</h2>
              <p>{new Date(receipt.completedAt).toLocaleString()}</p>
              <p className="id">{receipt.id}</p>
              <Counts result={receipt.result} />
              <p>
                {receipt.result.rejected > 0
                  ? 'Some rows were rejected and quarantined; the other rows were processed.'
                  : 'No rows were rejected.'}
              </p>
              {receipt.result.rejected > 0 && (
                <button
                  type="button"
                  disabled={busy}
                  onClick={() => {
                    setError('');
                    resetUpload(receipt);
                    fileInput.current?.focus();
                  }}
                >
                  Upload corrected CSV
                </button>
              )}
              <div className="retry-history">
                <h3>Correction history</h3>
                {retryHistoryError && (
                  <div>
                    <p role="alert">Couldn’t load correction history.</p>
                    <button disabled={busy} onClick={() => void changeRetryPage(receipt.id, retryOffset)}>
                      Reload correction history
                    </button>
                  </div>
                )}
                {priorReceipt && (
                  <p>
                    Follow-up to <span className="id">{priorReceipt.id}</span>.{' '}
                    <button disabled={busy} onClick={() => void viewReceipt(priorReceipt.id)}>
                      View prior receipt
                    </button>
                  </p>
                )}
                {retryHistory && (retryHistory.retries.length === 0 ? (
                  <p>No follow-up uploads on this page.</p>
                ) : (
                  <>
                    <p>Follow-up uploads are linked here. The link does not verify that each original rejection was fixed.</p>
                    <ul>
                      {retryHistory.retries.map((retry, index) => (
                        <li key={retry.id}>
                          <div>
                            <time>{new Date(retry.completedAt).toLocaleString()}</time>
                            <p>{retry.result.received} received · {retry.result.rejected} rejected</p>
                            <span className="id">{retry.id}</span>
                          </div>
                          <button disabled={busy} onClick={() => void viewReceipt(retry.id)}>
                            View follow-up receipt {retryOffset + index + 1}
                          </button>
                        </li>
                      ))}
                    </ul>
                  </>
                ))}
                {retryHistory && (retryOffset > 0 || retryHistory.hasMore) && (
                  <nav aria-label="Follow-up receipt pages">
                    <button disabled={busy || retryOffset === 0}
                      onClick={() => void changeRetryPage(receipt.id, retryOffset - 20)}>Previous follow-ups</button>
                    <button disabled={busy || !retryHistory.hasMore}
                      onClick={() => void changeRetryPage(receipt.id, retryOffset + 20)}>Next follow-ups</button>
                  </nav>
                )}
              </div>
              {receipt.result.rejected > 0 && (
                <div className="rejections">
                  <h3>Rejected rows</h3>
                  {!rejections ? (
                    <button disabled={busy} onClick={() => void changeRejectionPage(receipt.id, 0)}>
                      {busy ? 'Loading rejected rows…' : 'Retry loading rejected rows'}
                    </button>
                  ) : rejections.rows.length === 0 && rejectionCursor === 0 ? (
                    <p>Row-level details weren’t captured for this earlier import.</p>
                  ) : (
                    <>
                      <p>
                        Row numbers count CSV records, including the header as row 1.
                        Fix the indicated fields in your source CSV and upload it again.
                      </p>
                      <table aria-label="Rejected CSV rows">
                        <thead><tr><th scope="col">CSV row</th><th scope="col">Field</th><th scope="col">How to fix it</th></tr></thead>
                        <tbody>
                          {rejections.rows.map((row) => (
                            <tr key={row.rowNumber}>
                              <td>{row.rowNumber}</td><td>{row.field}</td><td>{row.reason}</td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                      {(rejectionCursor > 0 || rejections.hasMore) && (
                        <nav aria-label="Rejected row pages">
                          <button disabled={busy || rejectionCursor === 0}
                            onClick={() => void changeRejectionPage(receipt.id, 0)}>First page</button>
                          <button disabled={busy || !rejections.hasMore}
                            onClick={() => {
                              const last = rejections.rows[rejections.rows.length - 1];
                              if (last) void changeRejectionPage(receipt.id, last.rowNumber);
                            }}>Next rejected rows</button>
                        </nav>
                      )}
                    </>
                  )}
                </div>
              )}
            </section>
          )}
          <section>
            <div className="section-title">
              <h2>Completed history</h2>
              <button
                disabled={loadingHistory || busy}
                onClick={() => {
                  setError('');
                  void loadHistory(offset);
                }}
              >
                Refresh history
              </button>
            </div>
            <p>
              20 receipts per page, newest first.
            </p>
            {loadingHistory ? (
              <p role="status">Loading history…</p>
            ) : history.receipts.length === 0 ? (
              <p>No completed imports on this page.</p>
            ) : (
              <ul>
                {history.receipts.map((item) => (
                  <li key={item.id}>
                    <div>
                      <time>{new Date(item.completedAt).toLocaleString()}</time>
                      <p>
                        {item.result.received} received · {item.result.rejected}
                        {' rejected'}
                      </p>
                      <span className="id">{item.id}</span>
                    </div>
                    <button
                      disabled={busy}
                      onClick={() => void viewReceipt(item.id)}
                    >
                      View receipt
                    </button>
                  </li>
                ))}
              </ul>
            )}
            <nav aria-label="History pages">
              <button
                disabled={offset === 0 || loadingHistory || busy}
                onClick={() => void loadHistory(offset - 20)}
              >
                Previous
              </button>
              <span>Page {offset / 20 + 1}</span>
              <button
                disabled={!history.hasMore || loadingHistory || busy}
                onClick={() => void loadHistory(offset + 20)}
              >
                Next
              </button>
            </nav>
          </section>
          <section>
            <div className="section-title">
              <h2>Failed attempts</h2>
              <button
                type="button"
                disabled={failedHistoryLoading || busy}
                onClick={() => void loadFailedHistory(0)}
              >
                Refresh failed attempts
              </button>
            </div>
            <p>20 attempts per page, newest first. Failed attempts are not completed imports.</p>
            {failedHistoryError && <p role="alert">{failedHistoryError}</p>}
            {failedHistoryLoading ? (
              <p role="status">Loading failed attempts...</p>
            ) : failedHistory.attempts.length === 0 ? (
              <p>No failed attempts on this page.</p>
            ) : (
              <ul>
                {failedHistory.attempts.map((attempt) => (
                  <li key={attempt.id}>
                    <details>
                      <summary>
                        {attempt.status}{' · '}
                        <time dateTime={attempt.failedAt}>
                          {new Date(attempt.failedAt).toLocaleString()}
                        </time>
                        {' · '}
                        <span className="id">{attempt.id}</span>
                      </summary>
                      <p>{attempt.errorCode}</p>
                      <p>{attempt.guidance}</p>
                    </details>
                  </li>
                ))}
              </ul>
            )}
            <nav aria-label="Failed attempt pages">
              <button
                type="button"
                disabled={failedOffset === 0 || failedHistoryLoading || busy}
                onClick={() => void loadFailedHistory(Math.max(0, failedOffset - 20))}
              >
                Previous failed attempts
              </button>
              <span>Page {failedOffset / 20 + 1}</span>
              <button
                type="button"
                disabled={!failedHistory.hasMore || failedHistoryLoading || busy}
                onClick={() => void loadFailedHistory(failedOffset + 20)}
              >
                Next failed attempts
              </button>
            </nav>
          </section>
          </div>
        </>
      )}
      <footer>
        Local synthetic demonstration. No real program or personal data.
      </footer>
    </main>
  );
}
