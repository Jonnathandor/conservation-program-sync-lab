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
afterEach(() => vi.unstubAllGlobals());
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