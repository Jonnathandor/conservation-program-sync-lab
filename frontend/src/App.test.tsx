import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, expect, test, vi } from 'vitest';
import { App } from './App';
const result = {
  received: 2,
  created: 1,
  updated: 0,
  unchanged: 0,
  rejected: 1,
};
const receipt = {
  id: 'fixture-receipt',
  completedAt: '2026-10-30T04:00:00Z',
  result,
};
function json(body: unknown, status = 200, headers = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json', ...headers },
  });
}
afterEach(() => { vi.unstubAllGlobals(); sessionStorage.clear(); });
test('anonymous user sees a real server login link', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({}, 401)));
  render(<App />);
  expect(await screen.findByRole('link', { name: 'Sign in' })).toHaveAttribute(
    'href',
    '/login',
  );
  expect(
    screen.queryByRole('button', { name: 'Upload CSV' }),
  ).not.toBeInTheDocument();
});
test('uploads with CSRF, shows quarantine counters, and reloads history', async () => {
  const fetchMock = vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url === '/api/csrf')
      return json({ headerName: 'X-CSRF-TOKEN', token: 'test-token' });
    if (url === '/api/imports')
      return json(result, 201, { Location: '/api/imports/fixture-receipt' });
    if (url === '/api/imports/fixture-receipt') return json(receipt);
    if (url.endsWith('/retries?offset=0')) return json({ retryOf: null, retries: [], hasMore: false });
    if (url.endsWith('/rejections?afterRow=0'))
      return json({
        rows: [{ rowNumber: 3, field: 'source_updated_at', reason: 'Enter a date and time with an offset.' }],
        hasMore: false,
      });
    return json({ receipts: [receipt], hasMore: false });
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  await screen.findByText('Signed in as demo');
  await waitFor(() =>
    expect(
      screen.getByRole('button', { name: 'Refresh history' }),
    ).toBeEnabled(),
  );
  const user = userEvent.setup();
  await user.upload(
    screen.getByLabelText('CSV file'),
    new File(['synthetic'], 'demo.csv', { type: 'text/csv' }),
  );
  await user.click(screen.getByRole('button', { name: 'Upload CSV' }));
  expect(
    await screen.findByRole('heading', { name: 'Completed import' }),
  ).toBeInTheDocument();
  expect(screen.getByText(/Some rows were rejected/)).toBeInTheDocument();
  expect(await screen.findByRole('table', { name: 'Rejected CSV rows' })).toBeInTheDocument();
  expect(screen.getByRole('cell', { name: '3' })).toBeInTheDocument();
  expect(screen.getByRole('cell', { name: 'source_updated_at' })).toBeInTheDocument();
  expect(screen.getByText(/upload it again/)).toBeInTheDocument();
  const post = fetchMock.mock.calls.find(([url]) => url === '/api/imports');
  expect(post?.[1].headers).toEqual({ 'X-CSRF-TOKEN': 'test-token' });
  expect(post?.[1].body).toBeInstanceOf(FormData);
  expect(post?.[1].body.has('retryOf')).toBe(false);
});
test('header error is shown without claiming upload success and retry stays available', async () => {
  vi.stubGlobal(
    'fetch',
    vi.fn().mockImplementation(async (url: string) => {
      if (url === '/api/session') return json({ username: 'demo' });
      if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
      if (url === '/api/csrf')
        return json({ headerName: 'X-CSRF-TOKEN', token: 'test-token' });
      if (url === '/api/imports')
        return json(
          { code: 'INVALID_CSV_HEADERS', message: 'Headers must match.' },
          400,
        );
      return json({ receipts: [], hasMore: false });
    }),
  );
  render(<App />);
  await screen.findByText('Signed in as demo');
  await waitFor(() =>
    expect(
      screen.getByRole('button', { name: 'Refresh history' }),
    ).toBeEnabled(),
  );
  const user = userEvent.setup();
  await user.upload(
    screen.getByLabelText('CSV file'),
    new File(['bad'], 'bad.csv', { type: 'text/csv' }),
  );
  await user.click(screen.getByRole('button', { name: 'Upload CSV' }));
  expect(await screen.findByRole('alert')).toHaveTextContent(
    'Headers must match.',
  );
  expect(
    screen.queryByRole('heading', { name: 'Completed import' }),
  ).not.toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Upload CSV' })).toBeEnabled();
});
test('history failure is visible and a refresh retries', async () => {
  let reads = 0;
  vi.stubGlobal(
    'fetch',
    vi.fn().mockImplementation(async (url: string) => {
      if (url === '/api/session') return json({ username: 'demo' });
      if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
      if (reads++ === 0) throw new Error('Connection failed.');
      return json({ receipts: [], hasMore: false });
    }),
  );
  render(<App />);
  expect(await screen.findByRole('alert')).toHaveTextContent(
    'Connection failed.',
  );
  await userEvent.click(
    screen.getByRole('button', { name: 'Refresh history' }),
  );
  expect(
    await screen.findByText('No completed imports on this page.'),
  ).toBeInTheDocument();
  expect(screen.queryByRole('alert')).not.toBeInTheDocument();
});

test('shows a loading state until session check finishes', () => {
  vi.stubGlobal('fetch', vi.fn().mockReturnValue(new Promise(() => {})));
  render(<App />);
  expect(screen.getByRole('status')).toHaveTextContent('Checking session');
});
test('expired session during refresh clears private history and offers sign in', async () => {
  let reads = 0;
  vi.stubGlobal(
    'fetch',
    vi.fn().mockImplementation(async (url: string) => {
      if (url === '/api/session') return json({ username: 'demo' });
      if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
      return reads++ === 0
        ? json({ receipts: [receipt], hasMore: false })
        : json({}, 401);
    }),
  );
  render(<App />);
  await screen.findByText('fixture-receipt');
  await userEvent.click(
    screen.getByRole('button', { name: 'Refresh history' }),
  );
  expect(
    await screen.findByRole('link', { name: 'Sign in' }),
  ).toBeInTheDocument();
  expect(screen.queryByText('fixture-receipt')).not.toBeInTheDocument();
});

test('reopens rejection details from history and pages by the last CSV row', async () => {
  const fetchMock = vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.endsWith('/retries?offset=0')) return json({ retryOf: null, retries: [], hasMore: false });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url.endsWith('offset=0')) return json({ receipts: [receipt], hasMore: false });
    if (url.endsWith('/fixture-receipt')) return json(receipt);
    if (url.endsWith('afterRow=0'))
      return json({ rows: [{ rowNumber: 7, field: 'status', reason: 'Use an allowed status.' }], hasMore: true });
    if (url.endsWith('afterRow=7'))
      return json({ rows: [{ rowNumber: 12, field: 'area_hectares', reason: 'Enter a decimal.' }], hasMore: false });
    throw new Error(url);
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'View receipt' }));
  expect(await screen.findByRole('cell', { name: '7' })).toBeInTheDocument();
  const heading = screen.getByRole('heading', { name: 'Completed import' });
  await waitFor(() => expect(heading).toHaveFocus());

  // Reopening the same receipt must move focus back to its heading too.
  await user.click(screen.getByRole('button', { name: 'View receipt' }));
  await waitFor(() => expect(heading).toHaveFocus());

  await user.click(screen.getByRole('button', { name: 'Next rejected rows' }));
  expect(await screen.findByRole('cell', { name: '12' })).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Next rejected rows' })).toBeDisabled();
  await user.click(screen.getByRole('button', { name: 'First page' }));
  expect(await screen.findByRole('cell', { name: '7' })).toBeInTheDocument();
});

test('an earlier receipt with rejections does not claim there were no rejected rows', async () => {
  vi.stubGlobal('fetch', vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url.endsWith('/retries?offset=0')) return json({ retryOf: null, retries: [], hasMore: false });
    if (url.endsWith('offset=0')) return json({ receipts: [receipt], hasMore: false });
    if (url.endsWith('/fixture-receipt')) return json(receipt);
    return json({ rows: [], hasMore: false });
  }));
  render(<App />);
  await userEvent.click(await screen.findByRole('button', { name: 'View receipt' }));
  expect(await screen.findByText(/details weren’t captured/)).toBeInTheDocument();
  expect(screen.queryByText('No rows were rejected.')).not.toBeInTheDocument();
});

test('uploads a corrected file against the selected receipt and navigates both directions', async () => {
  const corrected = {
    ...receipt,
    id: 'corrected-receipt',
    result: { ...result, unchanged: 1, rejected: 0 },
  };
  let sent = false;
  const fetchMock = vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url === '/api/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'token' });
    if (url === '/api/imports?offset=0') return json({ receipts: [receipt], hasMore: false });
    if (url === '/api/imports/fixture-receipt') return json(receipt);
    if (url === '/api/imports/corrected-receipt') return json(corrected);
    if (url.endsWith('/rejections?afterRow=0'))
      return json({ rows: [{ rowNumber: 3, field: 'source_updated_at', reason: 'Enter a date.' }], hasMore: false });
    if (url.endsWith('/fixture-receipt/retries?offset=0'))
      return json({ retryOf: null, retries: sent ? [corrected] : [], hasMore: false });
    if (url.endsWith('/corrected-receipt/retries?offset=0'))
      return json({ retryOf: receipt, retries: [], hasMore: false });
    if (url === '/api/imports') {
      sent = true;
      return json(corrected.result, 201, { Location: '/api/imports/corrected-receipt' });
    }
    throw new Error(url);
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'View receipt' }));
  await user.click(await screen.findByRole('button', { name: 'Upload corrected CSV' }));
  await user.upload(screen.getByLabelText('CSV file'), new File(['corrected'], 'corrected.csv', { type: 'text/csv' }));
  await user.click(screen.getByRole('button', { name: 'Upload CSV' }));
  const original = await screen.findByRole('button', { name: 'View prior receipt' });
  const post = fetchMock.mock.calls.find(([url]) => url === '/api/imports');
  expect(post?.[1].body.get('retryOf')).toBe(receipt.id);
  await user.click(original);
  await user.click(await screen.findByRole('button', { name: 'View follow-up receipt 1' }));
  expect(await screen.findByText('No rows were rejected.')).toBeInTheDocument();
});

test('browses accepted records and searches for an exact source ID', async () => {
  const record = {
    sourceId: 'SYN-DEMO-VALID-001',
    regionCode: 'MB',
    status: 'ACTIVE',
    areaHectares: 40,
    sourceUpdatedAt: '2026-08-05T14:00:00Z',
  };
  const fetchMock = vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url.startsWith('/api/imports?')) return json({ receipts: [], hasMore: false });
    if (url === '/api/records?offset=0') return json({ records: [record], hasMore: false });
    if (url === '/api/records?offset=0&sourceId=SYN-DEMO-BAD-TIME-001')
      return json({ records: [], hasMore: false });
    throw new Error(url);
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Accepted Records' }));
  expect(await screen.findByRole('cell', { name: record.sourceId })).toBeInTheDocument();
  await user.type(screen.getByRole('searchbox', { name: 'Source ID' }), 'SYN-DEMO-BAD-TIME-001');
  await user.click(screen.getByRole('button', { name: 'Search' }));
  expect(await screen.findByText('No accepted record matches that source ID.')).toBeInTheDocument();
  expect(screen.queryByRole('cell', { name: record.sourceId })).not.toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: 'Clear search' }));
  expect(await screen.findByRole('cell', { name: record.sourceId })).toBeInTheDocument();
});

test('accepted record browsing continues to the next page and supports retry after an error', async () => {
  const row = {
    sourceId: 'SYN-FIRST', regionCode: 'MB', status: 'ACTIVE',
    areaHectares: 12, sourceUpdatedAt: '2026-08-05T14:00:00Z',
  };
  let failOnce = true;
  vi.stubGlobal('fetch', vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url.startsWith('/api/imports?')) return json({ receipts: [], hasMore: false });
    if (url === '/api/records?offset=0') return json({ records: [row], hasMore: true });
    if (url === '/api/records?offset=20') {
      if (failOnce) {
        failOnce = false;
        return json({ message: 'Could not load page 2.' }, 503);
      }
      return json({ records: [{ ...row, sourceId: 'SYN-SECOND' }], hasMore: false });
    }
    throw new Error(url);
  }));
  render(<App />);
  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Accepted Records' }));
  await user.click(await screen.findByRole('button', { name: 'Next records' }));
  expect(await screen.findByRole('alert')).toHaveTextContent('Could not load page 2.');
  expect(screen.queryByRole('cell', { name: 'SYN-FIRST' })).not.toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: 'Retry loading records' }));
  expect(await screen.findByRole('cell', { name: 'SYN-SECOND' })).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Next records' })).toBeDisabled();
  await user.click(screen.getByRole('button', { name: 'Previous records' }));
  expect(await screen.findByRole('cell', { name: 'SYN-FIRST' })).toBeInTheDocument();
});
test('shows failed attempts after remount', async () => {
  const attempt = {
    id: 'failed-fixture-id',
    status: 'FAILED',
    failedAt: '2026-10-30T04:00:00Z',
    errorCode: 'INVALID_CSV_HEADERS',
    guidance: 'Use the required CSV headers.',
  };
  vi.stubGlobal('fetch', vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url === '/api/imports?offset=0') return json({ receipts: [], hasMore: false });
    if (url === '/api/imports/failed-attempts?offset=0') return json({ attempts: [attempt], hasMore: false });
    throw new Error(url);
  }));
  const first = render(<App />);
  await screen.findByText(attempt.id);
  let section = screen.getByRole('heading', { name: 'Failed attempts' }).closest('section');
  expect(section).toHaveTextContent(attempt.id);
  expect(section).toHaveTextContent(new Date(attempt.failedAt).toLocaleString());
  expect(section).toHaveTextContent(attempt.errorCode);
  expect(section).toHaveTextContent(attempt.guidance);
  first.unmount();
  render(<App />);
  await screen.findByText(attempt.id);
  section = screen.getByRole('heading', { name: 'Failed attempts' }).closest('section');
  expect(section).toHaveTextContent(attempt.id);
  expect(section).toHaveTextContent(new Date(attempt.failedAt).toLocaleString());
  expect(section).toHaveTextContent(attempt.errorCode);
  expect(section).toHaveTextContent(attempt.guidance);
});

test('recovers a committed upload after its response is lost', async () => {
  let attemptId = '';
  const fetchMock = vi.fn().mockImplementation(async (url: string, init?: RequestInit) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url === '/api/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'test-token' });
    if (url === '/api/imports' && init?.method === 'POST') {
      attemptId = String((init.body as FormData).get('attemptId') ?? '');
      throw new TypeError('Lost response');
    }
    if (attemptId && url === `/api/imports/attempts/${attemptId}`) return json({ state: 'SUCCEEDED', reclaimable: false, receiptUri: `/api/imports/${receipt.id}` });
    if (url === `/api/imports/${receipt.id}`) return json(receipt);
    if (url.endsWith('/retries?offset=0')) return json({ retryOf: null, retries: [], hasMore: false });
    if (url.endsWith('/rejections?afterRow=0')) return json({ rows: [], hasMore: false });
    return json({ receipts: [], hasMore: false });
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  await screen.findByText('Signed in as demo');
  await waitFor(() => expect(screen.getByRole('button', { name: 'Refresh history' })).toBeEnabled());
  const user = userEvent.setup();
  await user.upload(screen.getByLabelText('CSV file'), new File(['synthetic'], 'demo.csv', { type: 'text/csv' }));
  await user.click(screen.getByRole('button', { name: 'Upload CSV' }));
  await waitFor(() => expect(attemptId).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i));
  expect(await screen.findByRole('heading', { name: 'Completed import' })).toBeInTheDocument();
  expect(screen.getByText(receipt.id)).toBeInTheDocument();
  expect(fetchMock.mock.calls.some(([url]) => url === `/api/imports/attempts/${attemptId}`)).toBe(true);
  expect(fetchMock.mock.calls.some(([url]) => url === `/api/imports/${receipt.id}`)).toBe(true);
  expect(fetchMock.mock.calls.filter(([url, init]) => url === '/api/imports' && init?.method === 'POST')).toHaveLength(1);
});

test('recovers a completed pending upload on reload', async () => {
  const attemptId = '123e4567-e89b-42d3-a456-426614174000';
  sessionStorage.setItem('meadowline.pendingUpload', JSON.stringify({ username: 'demo', attemptId, retryOf: null, digest: 'digest' }));
  const fetchMock = vi.fn().mockImplementation(async (url: string, init?: RequestInit) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url === `/api/imports/attempts/${attemptId}`) return json({ state: 'SUCCEEDED', reclaimable: false, receiptUri: `/api/imports/${receipt.id}` });
    if (url === `/api/imports/${receipt.id}`) return json(receipt);
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url.endsWith('/retries?offset=0')) return json({ retryOf: null, retries: [], hasMore: false });
    if (url.endsWith('/rejections?afterRow=0')) return json({ rows: [], hasMore: false });
    return json({ receipts: [], hasMore: false });
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  expect(await screen.findByRole('heading', { name: 'Completed import' })).toBeInTheDocument();
  expect(screen.getByText(receipt.id)).toBeInTheDocument();
  expect(sessionStorage.getItem('meadowline.pendingUpload')).toBeNull();
  expect(fetchMock.mock.calls.filter(([url, init]) => url === '/api/imports' && init?.method === 'POST')).toHaveLength(0);
});

test('keeps metadata for an unresolved upload before POST', async () => {
  const attemptId = '123e4567-e89b-42d3-a456-426614174000';
  vi.stubGlobal('crypto', { randomUUID: () => attemptId, subtle: { digest: async () => new Uint8Array(32).buffer } });
  let saved: string | null = null;
  const fetchMock = vi.fn().mockImplementation(async (url: string, init?: RequestInit) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url === '/api/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'test-token' });
    if (url === '/api/imports' && init?.method === 'POST') { saved = sessionStorage.getItem('meadowline.pendingUpload'); throw new TypeError('Lost response'); }
    if (url === `/api/imports/attempts/${attemptId}`) return json({ state: 'RUNNING', reclaimable: false, receiptUri: null });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    return json({ receipts: [], hasMore: false });
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  await screen.findByText('Signed in as demo');
  await waitFor(() => expect(screen.getByRole('button', { name: 'Refresh history' })).toBeEnabled());
  const user = userEvent.setup();
  await user.upload(screen.getByLabelText('CSV file'), new File(['private csv bytes'], 'demo.csv', { type: 'text/csv' }));
  await user.click(screen.getByRole('button', { name: 'Upload CSV' }));
  await waitFor(() => expect(saved).not.toBeNull());
  expect(JSON.parse(saved!)).toMatchObject({ username: 'demo', attemptId, retryOf: null, digest: '0'.repeat(64) });
  expect(saved).not.toContain('private csv bytes');
  expect(await screen.findByText(/still in progress/i)).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Upload CSV' })).toBeDisabled();
});

test('reclaims only matching bytes with the original identity', async () => {
  const attemptId = '123e4567-e89b-42d3-a456-426614174000';
  const digest = vi.fn().mockResolvedValueOnce(new Uint8Array(32).fill(1).buffer).mockResolvedValueOnce(new Uint8Array(32).buffer);
  vi.stubGlobal('crypto', { subtle: { digest } });
  sessionStorage.setItem('meadowline.pendingUpload', JSON.stringify({ username: 'demo', attemptId, retryOf: 'parent', digest: '0'.repeat(64) }));
  let posted: FormData | null = null;
  const fetchMock = vi.fn().mockImplementation(async (url: string, init?: RequestInit) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url === `/api/imports/attempts/${attemptId}`) return json({ state: 'STALLED', reclaimable: true, receiptUri: null });
    if (url === '/api/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'test-token' });
    if (url === '/api/imports' && init?.method === 'POST') { posted = init.body as FormData; return json(result, 201, { Location: `/api/imports/${receipt.id}` }); }
    if (url === `/api/imports/${receipt.id}`) return json(receipt);
    if (url.endsWith('/retries?offset=0')) return json({ retryOf: null, retries: [], hasMore: false });
    if (url.endsWith('/rejections?afterRow=0')) return json({ rows: [], hasMore: false });
    return json({ receipts: [], hasMore: false });
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  expect(await screen.findByText(/can be reclaimed/i)).toBeInTheDocument();
  const user = userEvent.setup();
  await user.upload(screen.getByLabelText('CSV file'), new File(['changed'], 'changed.csv', { type: 'text/csv' }));
  await user.click(screen.getByRole('button', { name: 'Retry upload' }));
  expect(await screen.findByText(/does not match/i)).toBeInTheDocument();
  expect(posted).toBeNull();
  await user.upload(screen.getByLabelText('CSV file'), new File(['original'], 'original.csv', { type: 'text/csv' }));
  await user.click(screen.getByRole('button', { name: 'Retry upload' }));
  expect(await screen.findByRole('heading', { name: 'Completed import' })).toBeInTheDocument();
  expect(posted!.get('attemptId')).toBe(attemptId);
  expect(posted!.get('retryOf')).toBe('parent');
  expect(sessionStorage.getItem('meadowline.pendingUpload')).toBeNull();
});

test('retries an unknown attempt with its original identity', async () => {
  const attemptId = '123e4567-e89b-42d3-a456-426614174000';
  vi.stubGlobal('crypto', { subtle: { digest: vi.fn().mockResolvedValue(new Uint8Array(32).buffer) } });
  sessionStorage.setItem('meadowline.pendingUpload', JSON.stringify({ username: 'demo', attemptId, retryOf: 'parent', digest: '0'.repeat(64) }));
  let posted: FormData | null = null;
  const fetchMock = vi.fn().mockImplementation(async (url: string, init?: RequestInit) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url === `/api/imports/attempts/${attemptId}`) return json({ message: 'Not found' }, 404);
    if (url === '/api/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'test-token' });
    if (url === '/api/imports' && init?.method === 'POST') { posted = init.body as FormData; return json(result, 201, { Location: `/api/imports/${receipt.id}` }); }
    if (url === `/api/imports/${receipt.id}`) return json(receipt);
    if (url.endsWith('/retries?offset=0')) return json({ retryOf: null, retries: [], hasMore: false });
    if (url.endsWith('/rejections?afterRow=0')) return json({ rows: [], hasMore: false });
    return json({ receipts: [], hasMore: false });
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  expect(await screen.findByText(/no attempt was found/i)).toBeInTheDocument();
  expect(posted).toBeNull();
  const user = userEvent.setup();
  await user.upload(screen.getByLabelText('CSV file'), new File(['original'], 'original.csv', { type: 'text/csv' }));
  await user.click(screen.getByRole('button', { name: 'Retry upload' }));
  expect(await screen.findByRole('heading', { name: 'Completed import' })).toBeInTheDocument();
  expect(posted!.get('attemptId')).toBe(attemptId);
  expect(posted!.get('retryOf')).toBe('parent');
  expect(sessionStorage.getItem('meadowline.pendingUpload')).toBeNull();
});
test('keeps an attempt conflict unresolved across reload', async () => {
  const attemptId = '123e4567-e89b-42d3-a456-426614174000';
  vi.stubGlobal('crypto', { subtle: { digest: vi.fn().mockResolvedValue(new Uint8Array(32).buffer) } });
  sessionStorage.setItem('meadowline.pendingUpload', JSON.stringify({ username: 'demo', attemptId, retryOf: null, digest: '0'.repeat(64) }));
  let posts = 0;
  const fetchMock = vi.fn().mockImplementation(async (url: string, init?: RequestInit) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url === `/api/imports/attempts/${attemptId}`) return posts ? json({ state: 'SUCCEEDED', reclaimable: false, receiptUri: `/api/imports/${receipt.id}` }) : json({ state: 'STALLED', reclaimable: true, receiptUri: null });
    if (url === '/api/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'test-token' });
    if (url === '/api/imports' && init?.method === 'POST') { posts++; return json({ code: 'ATTEMPT_CONFLICT', message: 'Attempt ID is bound to different input.' }, 409); }
    if (url === `/api/imports/${receipt.id}`) return json(receipt);
    if (url.endsWith('/retries?offset=0')) return json({ retryOf: null, retries: [], hasMore: false });
    if (url.endsWith('/rejections?afterRow=0')) return json({ rows: [], hasMore: false });
    return json({ receipts: [], hasMore: false });
  });
  vi.stubGlobal('fetch', fetchMock);
  const { unmount } = render(<App />);
  expect(await screen.findByText(/can be reclaimed/i)).toBeInTheDocument();
  const user = userEvent.setup();
  await user.upload(screen.getByLabelText('CSV file'), new File(['original'], 'original.csv', { type: 'text/csv' }));
  await user.click(screen.getByRole('button', { name: 'Retry upload' }));
  expect(await screen.findByText(/different input/i)).toBeInTheDocument();
  unmount();
  render(<App />);
  expect(await screen.findByText(/different input/i)).toBeInTheDocument();
  expect(screen.queryByRole('heading', { name: 'Completed import' })).not.toBeInTheDocument();
  expect(fetchMock.mock.calls.filter(([url]) => url === `/api/imports/attempts/${attemptId}`)).toHaveLength(1);
  expect(posts).toBe(1);
  expect(sessionStorage.getItem('meadowline.pendingUpload')).not.toBeNull();
  expect(screen.getByRole('button', { name: 'Check upload status' })).toBeDisabled();
  expect(screen.getByText(/does not undo any import/i)).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: 'Forget recovery' }));
  expect(sessionStorage.getItem('meadowline.pendingUpload')).toBeNull();
  expect(screen.getByRole('button', { name: 'Upload CSV' })).toBeDisabled();
});
test("keeps pending identity when status fails on reload", async () => {
  const attemptId = "123e4567-e89b-42d3-a456-426614174000";
  sessionStorage.setItem(
    "meadowline.pendingUpload",
    JSON.stringify({
      username: "demo",
      attemptId,
      retryOf: null,
      digest: "digest",
    }),
  );
  const fetchMock = vi
    .fn()
    .mockImplementation(async (url: string, init?: RequestInit) => {
      if (url === "/api/session") return json({ username: "demo" });
      if (url === `/api/imports/attempts/${attemptId}`)
        return json({ message: "Unavailable" }, 503);
      if (url.startsWith("/api/imports/failed-attempts"))
        return json({ attempts: [], hasMore: false });
      return json({ receipts: [], hasMore: false });
    });
  vi.stubGlobal("fetch", fetchMock);
  render(<App />);
  expect(
    await screen.findByText(/could not check the previous upload/i),
  ).toBeInTheDocument();
  const user = userEvent.setup();
  await user.upload(
    screen.getByLabelText("CSV file"),
    new File(["same"], "same.csv", { type: "text/csv" }),
  );
  expect(screen.getByRole("button", { name: "Upload CSV" })).toBeDisabled();
  expect(
    screen.getByRole("button", { name: "Check upload status" }),
  ).toBeEnabled();
  expect(sessionStorage.getItem("meadowline.pendingUpload")).not.toBeNull();
  expect(
    fetchMock.mock.calls.filter(
      ([url, init]) => url === "/api/imports" && init?.method === "POST",
    ),
  ).toHaveLength(0);
});

test('checks status after an in-progress response', async () => {
  const attemptId = '123e4567-e89b-42d3-a456-426614174000';
  vi.stubGlobal('crypto', { randomUUID: () => attemptId, subtle: { digest: vi.fn().mockResolvedValue(new Uint8Array(32).buffer) } });
  const fetchMock = vi.fn().mockImplementation(async (url: string, init?: RequestInit) => {
  if (url === '/api/session') return json({ username: 'demo' });
  if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
  if (url === '/api/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'test-token' });
  if (url === '/api/imports' && init?.method === 'POST') return json({ code: 'ATTEMPT_IN_PROGRESS', message: 'Upload is in progress.' }, 409);
  if (url === `/api/imports/attempts/${attemptId}`) return json({ state: 'RUNNING', reclaimable: false, receiptUri: null });
  return json({ receipts: [], hasMore: false });
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  const user = userEvent.setup();
  await user.upload(await screen.findByLabelText('CSV file'), new File(['original'], 'original.csv', { type: 'text/csv' }));
  await user.click(screen.getByRole('button', { name: 'Upload CSV' }));
  expect(await screen.findByText(/still in progress/i)).toBeInTheDocument();
  expect(fetchMock.mock.calls.filter(([url]) => url === `/api/imports/attempts/${attemptId}`)).toHaveLength(1);
  expect(fetchMock.mock.calls.filter(([url, init]) => url === '/api/imports' && init?.method === 'POST')).toHaveLength(1);
  expect(sessionStorage.getItem('meadowline.pendingUpload')).not.toBeNull();
  expect(screen.getByRole('button', { name: 'Upload CSV' })).toBeDisabled();
});

test('offers sign in when a manual status check expires the session', async () => {
  const attemptId = '123e4567-e89b-42d3-a456-426614174000';
  let checks = 0;
  sessionStorage.setItem('meadowline.pendingUpload', JSON.stringify({ username: 'demo', attemptId, retryOf: null, digest: 'digest' }));
  vi.stubGlobal('fetch', vi.fn().mockImplementation(async (url: string) => {
  if (url === '/api/session') return json({ username: 'demo' });
  if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
  if (url === `/api/imports/attempts/${attemptId}`) return checks++ === 0 ? json({ state: 'RUNNING', reclaimable: false, receiptUri: null }) : json({}, 401);
  return json({ receipts: [receipt], hasMore: false });
  }));
  render(<App />);
  await screen.findByText(/still in progress/i);
  await userEvent.click(screen.getByRole('button', { name: 'Check upload status' }));
  expect(await screen.findByRole('link', { name: 'Sign in' })).toBeInTheDocument();
  expect(screen.queryByText('fixture-receipt')).not.toBeInTheDocument();
  expect(sessionStorage.getItem('meadowline.pendingUpload')).not.toBeNull();
});

test('does not recover or overwrite another user’s pending upload', async () => {
  const attemptId = '123e4567-e89b-42d3-a456-426614174000';
  const stored = JSON.stringify({ username: 'other', attemptId, retryOf: null, digest: 'digest' });
  sessionStorage.setItem('meadowline.pendingUpload', stored);
  const fetchMock = vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    return json({ receipts: [], hasMore: false });
  });
  vi.stubGlobal('fetch', fetchMock);
  render(<App />);
  expect(await screen.findByText(/belongs to another user/i)).toBeInTheDocument();
  await userEvent.upload(screen.getByLabelText('CSV file'), new File(['original'], 'original.csv', { type: 'text/csv' }));
  expect(screen.getByRole('button', { name: 'Upload CSV' })).toBeDisabled();
  expect(screen.getByRole('button', { name: 'Check upload status' })).toBeDisabled();
  expect(fetchMock.mock.calls.filter(([url]) => url === `/api/imports/attempts/${attemptId}`)).toHaveLength(0);
  expect(fetchMock.mock.calls.filter(([url, init]) => url === '/api/imports' && init?.method === 'POST')).toHaveLength(0);
  expect(sessionStorage.getItem('meadowline.pendingUpload')).toBe(stored);
  });

  test('offers sign in when startup status check expires the session', async () => {
    const attemptId = '123e4567-e89b-42d3-a456-426614174000';
    const stored = JSON.stringify({ username: 'demo', attemptId, retryOf: null, digest: 'digest' });
    sessionStorage.setItem('meadowline.pendingUpload', stored);
    vi.stubGlobal('fetch', vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url === `/api/imports/attempts/${attemptId}`) return json({}, 401);
    return json({ receipts: [receipt], hasMore: false });
    }));
    render(<App />);
    expect(await screen.findByRole('link', { name: 'Sign in' })).toBeInTheDocument();
    expect(screen.queryByText('fixture-receipt')).not.toBeInTheDocument();
    expect(sessionStorage.getItem('meadowline.pendingUpload')).toBe(stored);
  });

  test('blocks retry while a manual status check is pending', async () => {
    const attemptId = '123e4567-e89b-42d3-a456-426614174000';
    let checks = 0;
    sessionStorage.setItem('meadowline.pendingUpload', JSON.stringify({ username: 'demo', attemptId, retryOf: null, digest: 'digest' }));
    vi.stubGlobal('fetch', vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url === `/api/imports/attempts/${attemptId}`) {
    if (checks++ === 0) return json({}, 404);
    return new Promise<Response>(() => {});
    }
    return json({ receipts: [], hasMore: false });
  }));
  render(<App />);
  await screen.findByText(/No attempt was found/i);
  await userEvent.upload(screen.getByLabelText('CSV file'), new File(['original'], 'original.csv', { type: 'text/csv' }));
  const retry = screen.getByRole('button', { name: 'Retry upload' });
  expect(retry).toBeEnabled();
  await userEvent.click(screen.getByRole('button', { name: 'Check upload status' }));
  expect(screen.getByRole('button', { name: 'Check upload status' })).toBeDisabled();
  expect(retry).toBeDisabled();
  });
test('blocks overlapping startup status checks', async () => {
  const attemptId = '123e4567-e89b-42d3-a456-426614174000';
  let checked = false;
  sessionStorage.setItem('meadowline.pendingUpload', JSON.stringify({ username: 'demo', attemptId, retryOf: null, digest: 'digest' }));
  vi.stubGlobal('fetch', vi.fn().mockImplementation(async (url: string) => {
    if (url === '/api/session') return json({ username: 'demo' });
    if (url.startsWith('/api/imports/failed-attempts')) return json({ attempts: [], hasMore: false });
    if (url === `/api/imports/attempts/${attemptId}`) { checked = true; return new Promise<Response>(() => {}); }
    return json({ receipts: [], hasMore: false });
  }));
  render(<App />);
  await waitFor(() => expect(checked).toBe(true));
  expect(screen.queryByRole('button', { name: 'Check upload status' })).not.toBeInTheDocument();
});