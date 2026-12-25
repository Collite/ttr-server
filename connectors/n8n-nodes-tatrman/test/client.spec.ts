// SPDX-License-Identifier: Apache-2.0
import { expect, it, vi } from 'vitest';
import type { ILoadOptionsFunctions } from 'n8n-workflow';
import { AutomationClient } from '../src/client';
import { harness } from './harness';
const client = (h: ReturnType<typeof harness>) => new AutomationClient(h.context as unknown as ILoadOptionsFunctions);

it('keeps a gateway prefix and only ever reads', async () => {
  const h = harness({}, () => ({ runs: [], next: null }));
  h.context.getCredentials = vi.fn().mockResolvedValue({ baseUrl: 'https://gw/tatrman/', token: 'secret' });
  await client(h).runs({ deployment: 'd' });
  await client(h).descriptor();
  expect(h.request.mock.calls.map(call => [call[1].method, call[1].url])).toEqual([
    ['GET', 'https://gw/tatrman/automation/runs'], ['GET', 'https://gw/tatrman/automation/'],
  ]);
});
it('a failed request never shows the bearer', async () => {
  const h = harness({}, () => { throw new Error('timeout with secret'); });
  const error = await client(h).descriptor().catch(error => error);
  expect(error.message).toBe('Tatrman request failed');
  expect(JSON.stringify(error)).not.toContain('secret');
});
it('a refusal carries its code, message and detail', async () => {
  const h = harness({}, () => ({ statusCode: 403, body: { error: { code: 'identity', message: 'no grant', detail: { need: 'x' } } } }));
  const error = await client(h).runs({}).catch(error => error);
  expect(error.message).toBe('identity: no grant');
  expect(error.context).toMatchObject({ code: 'identity', detail: { need: 'x' } });
});
it('refuses a redirect and a Base URL with credentials in it', async () => {
  const h = harness({}, () => ({ statusCode: 302, body: '' }));
  await expect(client(h).descriptor()).rejects.toThrow('Unexpected redirect');
  h.context.getCredentials = vi.fn().mockResolvedValue({ baseUrl: 'https://user:pass@gw' });
  await expect(client(h).descriptor()).rejects.toThrow('must not contain credentials');
  expect(h.request).toHaveBeenCalledTimes(1);
});
