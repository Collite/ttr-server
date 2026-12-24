// SPDX-License-Identifier: Apache-2.0
import type { ILoadOptionsFunctions } from 'n8n-workflow';
import { AutomationClient } from './client';
export const loadOptions = {
  async getDeployments(this: ILoadOptionsFunctions) {
    const { deployments } = await new AutomationClient(this).descriptor();
    return deployments.map(entry => ({ name: String(entry.name), value: String(entry.name) }));
  },
};
