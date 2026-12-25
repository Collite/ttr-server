// SPDX-License-Identifier: Apache-2.0
import { readFileSync } from 'node:fs';
import { expect, it } from 'vitest';
import type { ILoadOptionsFunctions } from 'n8n-workflow';
import { loadOptions } from '../src/options';
import { harness } from './harness';
const fixture = (name: string) => JSON.parse(readFileSync(new URL(`./fixtures/${name}.json`, import.meta.url), 'utf8'));
it('loads deployments from the Server descriptor fixture', async () => {
  const descriptor = fixture('descriptor');
  const h = harness({}, () => descriptor);
  expect(await loadOptions.getDeployments.call(h.context as unknown as ILoadOptionsFunctions)).toContainEqual({ name: descriptor.deployments[0].name, value: descriptor.deployments[0].name });
});
