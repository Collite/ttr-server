// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it, vi } from 'vitest';
import type { IPollFunctions } from 'n8n-workflow';
import { TatrmanTrigger } from '../nodes/Tatrman/TatrmanTrigger.node';
import { harness } from './harness';

const trigger = new TatrmanTrigger();
const deployment = 'release_morning';
const since = '2026-11-20T07:00:00.000Z';

function pollFixture(respond: Parameters<typeof harness>[1], configuredSince = since) {
  const parameters: Record<string, string> = { deployment, since: configuredSince };
  const h = harness(parameters, respond);
  const context = Object.assign(h.context, {
    getNodeParameter: (key: string, fallback?: unknown) => parameters[key] ?? fallback,
  }) as unknown as IPollFunctions;
  return { ...h, parameters, context };
}

function closedRun(runId: string, startedAt: string) {
  return { runId, deployment, status: 'closed', startedAt, protocolRef: `/automation/runs/${runId}/protocol` };
}

describe('Tatrman Trigger polling', () => {
  it('lists every page of closed runs by deployment and since, emitting one item per run', async () => {
    const first = closedRun('r1', '2026-11-20T07:01:00.000Z');
    const second = closedRun('r2', '2026-11-20T07:02:00.000Z');
    const h = pollFixture(options => options.qs?.cursor
      ? { runs: [first], next: null }
      : { runs: [second], next: 'page-2' });

    const items = (await trigger.poll.call(h.context))?.[0];

    expect(h.request).toHaveBeenNthCalledWith(1, 'tatrmanAutomationApi', expect.objectContaining({
      method: 'GET',
      url: 'https://fake.test/automation/runs',
      qs: { deployment, since, status: 'closed' },
    }));
    expect(h.request).toHaveBeenNthCalledWith(2, 'tatrmanAutomationApi', expect.objectContaining({
      qs: { deployment, since, status: 'closed', cursor: 'page-2' },
    }));
    expect(items).toHaveLength(2);
    expect(items?.map(item => item.json._tatrman)).toEqual(expect.arrayContaining([
      { run: first.runId, protocolRef: first.protocolRef },
      { run: second.runId, protocolRef: second.protocolRef },
    ]));
  });

  it('advances the saved cursor and suppresses duplicates across polls', async () => {
    const first = closedRun('r1', '2026-11-20T07:10:00.000Z');
    const second = closedRun('r2', '2026-11-20T07:11:00.000Z');
    let poll = 0;
    const h = pollFixture(() => ({ runs: ++poll === 1 ? [first] : [second, first], next: null }));

    expect((await trigger.poll.call(h.context))?.[0]).toHaveLength(1);
    expect(h.state.pollSince).toBe(first.startedAt);
    expect((await trigger.poll.call(h.context))?.[0].map(item => item.json._tatrman)).toEqual([
      { run: second.runId, protocolRef: second.protocolRef },
    ]);
    expect(h.state.pollSince).toBe(second.startedAt);
    expect(Date.parse(String(h.request.mock.calls[1][1].qs?.since))).toBeGreaterThan(Date.parse(since));
    expect(await trigger.poll.call(h.context)).toBeNull();
  });

  it('retains a blank Since first-poll bound on retry and emits the intervening run once', async () => {
    const run = closedRun('r1', '2026-11-20T07:00:15.000Z');
    const first = pollFixture(() => ({ statusCode: 503, body: { error: { code: 'unavailable' } } }), '');
    // n8n can rebuild the poll context and discard the failed attempt's static data.
    const retry = pollFixture(options => {
      const bound = Date.parse(String(options.qs?.since));
      return { runs: Date.parse(run.startedAt) > bound ? [run] : [], next: null };
    }, '');

    vi.useFakeTimers();
    try {
      vi.setSystemTime(new Date(since));
      await expect(trigger.poll.call(first.context)).rejects.toThrow();
      expect(first.state).toEqual({});
      expect(first.request.mock.calls[0][1].qs?.since).toBe(since);

      vi.setSystemTime(new Date('2026-11-20T07:01:00.000Z'));
      expect((await trigger.poll.call(retry.context))?.[0].map(item => item.json.runId)).toEqual([run.runId]);
      expect(retry.state.pollSince).toBe(run.startedAt);

      vi.setSystemTime(new Date('2026-11-20T07:02:00.000Z'));
      expect(await trigger.poll.call(retry.context)).toBeNull();
      expect(retry.request.mock.calls.map(([, options]) => options.qs?.since)).toEqual([since, since]);
    } finally {
      vi.useRealTimers();
    }
  });

  it('emits nothing when the list is empty', async () => {
    const h = pollFixture(() => ({ runs: [], next: null }));

    expect(await trigger.poll.call(h.context)).toBeNull();
    expect(h.request).toHaveBeenCalledTimes(1);
  });

  it('declares a poll-only trigger', () => {
    expect(trigger.description.polling).toBe(true);
    expect(trigger.description.webhooks).toBeUndefined();
    expect(trigger.description.properties.map(property => property.name)).toEqual(['deployment', 'since']);
  });
});

describe('Tatrman Trigger poll state', () => {
  const start = '2026-10-25T00:00:00Z';
  const listed = (runId: string, startedAt: string) => ({ runId, status: 'closed', protocolRef: 'protocol', startedAt });

  it('processes 12000 runs without retaining their entire history', async () => {
    let tick = 0;
    const h = pollFixture(() => ({ runs: [listed(`r${++tick}`, new Date(Date.parse(start) + tick * 60_000).toISOString())] }), start);
    for (let i = 0; i < 12000; i++) await trigger.poll.call(h.context);
    expect(Object.keys(h.state.pollSeen as object).length).toBeLessThanOrEqual(6);
  });

  it('does not commit partially processed state when a later page fails', async () => {
    const h = pollFixture(options => options.qs?.cursor
      ? { statusCode: 503, body: { error: { code: 'unavailable' } } }
      : { runs: [listed('r1', '2026-10-25T00:01:00Z')], next: 'page-2' }, start);
    await expect(trigger.poll.call(h.context)).rejects.toThrow();
    expect(h.state).toEqual({});
    expect(h.request.mock.calls[1][1].qs?.cursor).toBe('page-2');
  });

  it('retains state across ticks and resets on deployment change', async () => {
    const h = pollFixture(() => ({ runs: [listed('r', '2026-10-25T00:01:00Z')] }), start);
    expect((await trigger.poll.call(h.context))?.[0]).toHaveLength(1);
    expect(await trigger.poll.call(h.context)).toBeNull();
    h.parameters.deployment = 'other';
    expect((await trigger.poll.call(h.context))?.[0]).toHaveLength(1);
  });

  it('orders timestamps numerically and emits a late listed run exactly once', async () => {
    let tick = 0;
    const late = listed('r1', '2026-10-25T02:00:00+01:00');
    const seen = listed('r2', '2026-10-25T01:00:00.500Z');
    const h = pollFixture(() => ({ runs: ++tick === 1 ? [seen] : [late, seen] }), start);
    await trigger.poll.call(h.context);
    expect((await trigger.poll.call(h.context))?.[0].map(item => item.json.runId)).toEqual(['r1']);
    expect(h.state.pollSince).toBe('2026-10-25T01:00:00.500Z');
    expect(await trigger.poll.call(h.context)).toBeNull();
    expect(h.request.mock.calls[1][1].qs?.since).toBe('2026-10-25T00:55:00.500Z');
  });

  it('reads a Since without an offset in the workflow timezone', async () => {
    const h = pollFixture(() => ({ runs: [] }), '2026-10-23T00:00:00');
    h.context.getTimezone = () => 'Europe/Prague';
    await trigger.poll.call(h.context);
    expect(h.request.mock.calls[0][1].qs?.since).toBe('2026-10-22T22:00:00.000Z');
  });

  it('skips the second read of overlapping ticks and emits once', async () => {
    const h = pollFixture(() => ({ runs: [] }), start);
    let release!: (value: Awaited<ReturnType<typeof h.request>>) => void;
    h.request.mockImplementation(() => new Promise(resolve => { release = resolve; }));
    const first = trigger.poll.call(h.context);
    await vi.waitFor(() => expect(h.request).toHaveBeenCalledTimes(1));
    const second = await trigger.poll.call(h.context);
    release({ statusCode: 200, headers: {}, body: { runs: [listed('r', '2026-10-25T01:00:00Z')] } });
    expect((await first)?.[0]).toHaveLength(1);
    expect(second).toBeNull();
    expect(h.request).toHaveBeenCalledTimes(1);
  });
});
