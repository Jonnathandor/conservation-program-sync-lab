export class ApiError extends Error { constructor(readonly status: number, message: string) { super(message); } }
export class SignedOut extends Error {}

export async function api<T>(url: string, options?: RequestInit): Promise<T> {
  const response = await fetch(url, { credentials: 'same-origin', ...options });
  if (response.status === 401)
    throw new SignedOut('Your session ended. Please sign in again.');
  if (!response.ok) {
    if (response.status === 403)
      throw new Error(
        'Request denied. Refresh the page and sign in again if needed.',
      );
    const body = response.headers
      .get('content-type')
      ?.includes('application/json')
      ? await response.json()
      : null;
    throw new ApiError(response.status, body?.message || 'The request failed. Please try again.');
  }
  return response.json();
}
