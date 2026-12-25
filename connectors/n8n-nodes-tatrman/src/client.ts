// SPDX-License-Identifier: Apache-2.0
import { NodeApiError, NodeOperationError } from 'n8n-workflow';
import type { IDataObject, ILoadOptionsFunctions, IPollFunctions, JsonObject } from 'n8n-workflow';

type Context = ILoadOptionsFunctions | IPollFunctions;
export interface Descriptor extends IDataObject { deployments: IDataObject[] }
interface RunListing extends IDataObject { runId: string; status: string; startedAt: string; protocolRef: string }
const REQUEST_TIMEOUT_MS = 90_000;

/** Reads the governed door; n8n owns authentication and credential storage. */
export class AutomationClient {
  constructor(private readonly context: Context) {}

  private async get<T>(path: string, qs?: IDataObject): Promise<T> {
    const credentials = await this.context.getCredentials('tatrmanAutomationApi');
    const root = new URL(`${String(credentials.baseUrl).replace(/\/+$/, '')}/automation/`);
    if (root.username || root.password) throw new NodeOperationError(this.context.getNode(), 'Base URL must not contain credentials');
    const url = new URL(path, root).toString();
    let response;
    try {
      response = await this.context.helpers.httpRequestWithAuthentication.call(this.context, 'tatrmanAutomationApi', {
        method: 'GET', url, json: true, ...(qs ? { qs } : {}),
        returnFullResponse: true, ignoreHttpStatusErrors: true, disableFollowRedirect: true, timeout: REQUEST_TIMEOUT_MS,
      });
    } catch {
      // Do not expose a helper error's request configuration, which may contain the bearer.
      const error = new NodeApiError(this.context.getNode(), {}, { message: 'Tatrman request failed', description: 'The automation door could not be reached' });
      error.context = { location: url };
      throw error;
    }
    const status = Number(response.statusCode);
    const value = response.body as IDataObject;
    if (status >= 400) {
      const body = value && typeof value === 'object' ? value : {};
      const fault = body.error as IDataObject | undefined;
      const code = String(fault?.code ?? status);
      const error = new NodeApiError(this.context.getNode(), body as JsonObject, {
        message: `${code}: ${String(fault?.message ?? 'Tatrman request failed')}`,
        description: JSON.stringify(fault?.detail ?? value), httpCode: String(status),
      });
      error.context = { code, detail: fault?.detail, location: url };
      throw error;
    }
    if (status >= 300) throw new NodeOperationError(this.context.getNode(), 'Unexpected redirect from the automation door');
    return value as T;
  }

  descriptor() { return this.get<Descriptor>(''); }
  runs(query: IDataObject) { return this.get<{ runs: RunListing[]; next: string | null }>('runs', query); }
}
