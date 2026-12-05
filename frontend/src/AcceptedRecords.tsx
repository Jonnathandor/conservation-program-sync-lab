import { useEffect, useState, type FormEvent } from 'react';
import { api, SignedOut } from './api';

type RecordRow = {
  sourceId: string;
  regionCode: string;
  status: string;
  areaHectares: number;
  sourceUpdatedAt: string;
};
type RecordsPage = { records: RecordRow[]; hasMore: boolean };
const PAGE_SIZE = 20;

export function AcceptedRecords({ onSignedOut }: { onSignedOut: (error: SignedOut) => void }) {
  const [input, setInput] = useState('');
  const [query, setQuery] = useState({ sourceId: '', offset: 0 });
  const [page, setPage] = useState<RecordsPage | null>(null);
  const [error, setError] = useState('');

  useEffect(() => {
    const abort = new AbortController();
    const params = new URLSearchParams({ offset: String(query.offset) });
    if (query.sourceId) params.set('sourceId', query.sourceId);
    api<RecordsPage>(`/api/records?${params}`, { signal: abort.signal })
      .then((data) => {
        if (!abort.signal.aborted) setPage(data);
      })
      .catch((reason: unknown) => {
        if (abort.signal.aborted) return;
        if (reason instanceof SignedOut) onSignedOut(reason);
        else setError(reason instanceof Error ? reason.message : 'Could not load accepted records.');
      });
    return () => abort.abort();
  }, [query, onSignedOut]);

  function load(sourceId: string, offset: number) {
    setPage(null);
    setError('');
    setQuery({ sourceId, offset });
  }

  function search(event: FormEvent) {
    event.preventDefault();
    load(input.trim(), 0);
  }

  return (
    <section aria-labelledby="accepted-records-title">
      <h2 id="accepted-records-title">Accepted Records</h2>
      <p>Current accepted values, not a snapshot of a previous import. Search by exact, case-sensitive source ID.</p>
      <form className="records-search" role="search" onSubmit={search}>
        <div>
          <label htmlFor="record-source-id">Source ID</label>
          <input id="record-source-id" type="search" maxLength={100} value={input}
            onChange={(event) => setInput(event.target.value)} />
        </div>
        <div className="records-search-actions">
          <button type="submit">Search</button>
          <button type="button" disabled={!input && !query.sourceId} onClick={() => {
            setInput('');
            load('', 0);
          }}>Clear search</button>
        </div>
      </form>
      {query.sourceId && <p>Showing results for <strong>{query.sourceId}</strong>.</p>}
      {error ? (
        <>
          <p className="error" role="alert">{error}</p>
          <button onClick={() => load(query.sourceId, query.offset)}>Retry loading records</button>
        </>
      ) : !page ? (
        <p role="status">Loading accepted records…</p>
      ) : (
        <>
          {page.records.length === 0 ? (
            <p role="status">{query.sourceId
              ? 'No accepted record matches that source ID.'
              : 'No accepted records on this page.'}</p>
          ) : (
            <div className="records-table" tabIndex={0} role="region" aria-label="Scrollable accepted records table">
              <table aria-label="Accepted records">
                <thead>
                  <tr>
                    <th scope="col">Source ID</th>
                    <th scope="col">Region</th>
                    <th scope="col">Status</th>
                    <th scope="col">Area (ha)</th>
                    <th scope="col">Source updated at (UTC)</th>
                  </tr>
                </thead>
                <tbody>
                  {page.records.map((row) => (
                    <tr key={row.sourceId}>
                      <td>{row.sourceId}</td>
                      <td>{row.regionCode}</td>
                      <td>{row.status}</td>
                      <td>{row.areaHectares.toFixed(2)}</td>
                      <td><time dateTime={row.sourceUpdatedAt}>{row.sourceUpdatedAt}</time></td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          {!query.sourceId && (query.offset > 0 || page.hasMore) && (
            <nav aria-label="Accepted record pages">
              <button disabled={query.offset === 0} onClick={() => load('', query.offset - PAGE_SIZE)}>
                Previous records
              </button>
              <span>Page {query.offset / PAGE_SIZE + 1}</span>
              <button disabled={!page.hasMore} onClick={() => load('', query.offset + PAGE_SIZE)}>
                Next records
              </button>
            </nav>
          )}
        </>
      )}
    </section>
  );
}
