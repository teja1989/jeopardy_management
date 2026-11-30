import type {
  A2uiUserAction,
  AssistantChatResponse,
  AssistantStatusResponse,
} from '../components/a2ui/a2uiTypes';
import { SUPPORTED_A2UI_CATALOGS } from '../components/a2ui/a2uiTypes';
import type {
  AlertDeliveryDto,
  FalloutAssignment,
  FalloutRoutingOverview,
  FalloutRuleChangeResult,
  FalloutTeam,
  AlertRoutingRuleDto,
  AnalyticsFacetsResponse,
  AdminUsersResponse,
  AuthStatusResponse,
  ClusterScanSummary,
  CustomerJourneyResponse,
  CustomerOrdersResponse,
  JourneyResponse,
  JourneyScopeParam,
  FalloutWorkQueueResponse,
  DevOpsBottlenecksResponse,
  DryRunRequest,
  DryRunResponse,
  EntityTimelineResponse,
  EventAdapterRecord,
  EventAdapterRequest,
  ExecSummaryResponse,
  IncidentDto,
  JourneyBlueprintRecord,
  JourneyBlueprintRequest,
  JsonSearchRequest,
  JsonSearchResponse,
  LoginResponse,
  MilestoneTemplateRecord,
  MilestoneTemplateRequest,
  NotificationChannelDto,
  OrderFamilyRecord,
  PublishResponse,
  QueueSearchResponse,
  SliceBreakdownResponse,
  SseConnectionState,
  TimelineHistogramResponse,
  UiDeltaEvent,
  AnomalyDto,
  AnomalyRuleDto,
  OpenBreachesResponse,
  OverviewKpis,
  AnomalyRulesResponse,
  AttentionResponse,
} from './types';

const API_BASE = '/api/v1';

export interface ExecSummaryQuery {
  journeyRole?: JourneyScopeParam;
  hours?: number;
  from?: string;
  to?: string;
  orderFamily?: string;
  orderType?: string;
  itemType?: string;
  accountType?: string;
  channel?: string;
  region?: string;
  status?: string;
  dimKey?: string;
  dimVal?: string;
}

export interface DevOpsBottlenecksQuery {
  hours?: number;
  domain?: string;
  templateId?: string;
  errorCode?: string;
  orderType?: string;
  accountType?: string;
  assignedQueue?: string;
  limit?: number;
  dimKey?: string;
  dimVal?: string;
}

export interface TrackerQueueQuery {
  q?: string;
  status?: string;
  orderFamily?: string;
  orderType?: string;
  itemType?: string;
  accountType?: string;
  channel?: string;
  region?: string;
  hasActiveFallout?: boolean;
  errorCode?: string;
  assignedQueue?: string;
  customerId?: string;
  milestone?: string;
  milestoneStatus?: string;
  journeyRole?: JourneyScopeParam;
  dimKey?: string;
  dimVal?: string;
  from?: string;
  to?: string;
  sortBy?: 'attention' | 'newest' | 'oldest';
  limit?: number;
  offset?: number;
}

export interface SliceBreakdownQuery {
  journeyRole?: JourneyScopeParam;
  groupBy: string;
  from?: string;
  to?: string;
  hours?: number;
  orderFamily?: string;
  orderType?: string;
  itemType?: string;
  accountType?: string;
  channel?: string;
  region?: string;
  status?: string;
  dimKey?: string;
  dimVal?: string;
  limit?: number;
}

export interface ExportReportQuery {
  format: 'csv' | 'parquet';
  hours?: number;
  orderFamily?: string;
  orderType?: string;
  accountType?: string;
  channel?: string;
  templateId?: string;
  errorCode?: string;
  dimKey?: string;
  dimVal?: string;
}

function buildQueryString(params: Record<string, string | number | boolean | undefined>): string {
  const qs = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== '' && value !== 'ALL') {
      qs.set(key, String(value));
    }
  }
  const encoded = qs.toString();
  return encoded ? `?${encoded}` : '';
}

export class ApiError extends Error {
  status: number;
  constructor(message: string, status: number) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
  }
}

async function fetchJson<T>(url: string, init?: RequestInit): Promise<T> {
  const response = await fetch(url, {
    credentials: 'include',
    ...init,
    headers: {
      Accept: 'application/json',
      ...(init?.body ? { 'Content-Type': 'application/json' } : {}),
      ...(init?.headers ?? {}),
    },
  });

  if (!response.ok) {
    let detail = `${response.status} ${response.statusText}`;
    try {
      const errBody = (await response.json()) as { message?: string; error?: string };
      if (errBody.message) {
        detail = errBody.message;
      } else if (errBody.error) {
        detail = errBody.error;
      }
    } catch {
      // ignore non-JSON error body
    }
    if (response.status === 401 && !url.includes('/api/v1/auth/')) {
      window.dispatchEvent(new CustomEvent('jeopardy:auth-required'));
    }
    throw new ApiError(detail, response.status);
  }

  return (await response.json()) as T;
}

// ---------------------------------------------------------------------------
// Lightweight In-Memory Read Cache + In-Flight Promise Deduplication
// ---------------------------------------------------------------------------

interface CachedReadEntry<T> {
  value?: T;
  expiresAt: number;
  inFlight?: Promise<T>;
  generation: number;
}

const BLUEPRINTS_CACHE_TTL_MS = 60_000;
const FACETS_CACHE_TTL_MS = 30_000;

const blueprintsReadCache: CachedReadEntry<JourneyBlueprintRecord[]> = {
  expiresAt: 0,
  generation: 0,
};

const facetsReadCache: CachedReadEntry<AnalyticsFacetsResponse> = {
  expiresAt: 0,
  generation: 0,
};

function cachedRead<T>(
  entry: CachedReadEntry<T>,
  ttlMs: number,
  fetcher: () => Promise<T>,
  forceRefresh = false,
): Promise<T> {
  const now = Date.now();
  if (!forceRefresh && entry.value !== undefined && now < entry.expiresAt) {
    return Promise.resolve(entry.value);
  }
  if (!forceRefresh && entry.inFlight) {
    return entry.inFlight;
  }

  const reqGen = ++entry.generation;
  const request = fetcher()
    .then((result) => {
      if (entry.generation === reqGen) {
        entry.value = result;
        entry.expiresAt = Date.now() + ttlMs;
        entry.inFlight = undefined;
      }
      return result;
    })
    .catch((err) => {
      if (entry.generation === reqGen) {
        entry.inFlight = undefined;
      }
      throw err;
    });

  entry.inFlight = request;
  return request;
}

export function invalidateClientReadCaches(): void {
  blueprintsReadCache.generation += 1;
  blueprintsReadCache.value = undefined;
  blueprintsReadCache.expiresAt = 0;
  blueprintsReadCache.inFlight = undefined;

  facetsReadCache.generation += 1;
  facetsReadCache.value = undefined;
  facetsReadCache.expiresAt = 0;
  facetsReadCache.inFlight = undefined;
}

// ---------------------------------------------------------------------------
// Authentication API (Local Admin today -> Azure AD / Entra ID SSO later)
// ---------------------------------------------------------------------------

export function getAuthStatus(): Promise<AuthStatusResponse> {
  return fetchJson<AuthStatusResponse>(`${API_BASE}/auth/me`);
}

/** Starts Azure AD sign-in: the console redirects to Microsoft and back. */
export function startMicrosoftSignIn(): void {
  window.location.assign(`${API_BASE}/auth/login`);
}

export function getAdminUsers(): Promise<AdminUsersResponse> {
  return fetchJson<AdminUsersResponse>(`${API_BASE}/admin/users`);
}

export function loginAdmin(username: string, password: string): Promise<LoginResponse> {
  return fetchJson<LoginResponse>(`${API_BASE}/auth/login`, {
    method: 'POST',
    body: JSON.stringify({ username, password }),
  });
}

export function logoutAdmin(): Promise<{ authenticated: boolean }> {
  return fetchJson<{ authenticated: boolean }>(`${API_BASE}/auth/logout`, {
    method: 'POST',
  });
}

// ---------------------------------------------------------------------------
// A2UI v0.9 AI Chat Assistant API (Azure OpenAI primary + grounded tools)
// ---------------------------------------------------------------------------

export function getAssistantStatus(): Promise<AssistantStatusResponse> {
  return fetchJson<AssistantStatusResponse>(`${API_BASE}/assistant/status`);
}

export function sendAssistantChat(
  message: string,
  activeOrderId?: string,
): Promise<AssistantChatResponse> {
  return fetchJson<AssistantChatResponse>(`${API_BASE}/assistant/chat`, {
    method: 'POST',
    body: JSON.stringify({
      message,
      activeOrderId: activeOrderId || null,
      supportedCatalogIds: SUPPORTED_A2UI_CATALOGS,
    }),
  });
}

export function sendAssistantUserAction(
  userAction: A2uiUserAction,
): Promise<AssistantChatResponse> {
  return fetchJson<AssistantChatResponse>(`${API_BASE}/assistant/action`, {
    method: 'POST',
    body: JSON.stringify({
      userAction,
      supportedCatalogIds: SUPPORTED_A2UI_CATALOGS,
    }),
  });
}

// ---------------------------------------------------------------------------
// Analytics & Reporting Export API
// ---------------------------------------------------------------------------

export function getExecSummary(query: ExecSummaryQuery = {}): Promise<ExecSummaryResponse> {
  const params: Record<string, string | number | undefined> = {
    hours: query.hours ?? 24,
    from: query.from,
    to: query.to,
    orderFamily: query.orderFamily,
    orderType: query.orderType,
    itemType: query.itemType,
    accountType: query.accountType,
    channel: query.channel,
    region: query.region,
    status: query.status,
    journeyRole: query.journeyRole,
  };
  if (query.dimKey && query.dimKey.trim() && query.dimVal && query.dimVal.trim()) {
    params[`dim.${query.dimKey.trim()}`] = query.dimVal.trim();
  }
  return fetchJson<ExecSummaryResponse>(`${API_BASE}/analytics/exec-summary${buildQueryString(params)}`);
}

export function getDevOpsBottlenecks(
  query: DevOpsBottlenecksQuery = {},
): Promise<DevOpsBottlenecksResponse> {
  const params: Record<string, string | number | undefined> = {
    hours: query.hours ?? 24,
    domain: query.domain,
    templateId: query.templateId,
    errorCode: query.errorCode,
    orderType: query.orderType,
    accountType: query.accountType,
    assignedQueue: query.assignedQueue,
    limit: query.limit ?? 50,
  };
  if (query.dimKey && query.dimKey.trim() && query.dimVal && query.dimVal.trim()) {
    params[`dim.${query.dimKey.trim()}`] = query.dimVal.trim();
  }
  return fetchJson<DevOpsBottlenecksResponse>(
    `${API_BASE}/analytics/devops-bottlenecks${buildQueryString(params)}`,
  );
}

export function buildExportUrl(query: ExportReportQuery): string {
  const params: Record<string, string | number | undefined> = {
    format: query.format,
    hours: query.hours ?? 24,
    orderFamily: query.orderFamily,
    orderType: query.orderType,
    accountType: query.accountType,
    channel: query.channel,
    templateId: query.templateId,
    errorCode: query.errorCode,
  };
  if (query.dimKey && query.dimKey.trim() && query.dimVal && query.dimVal.trim()) {
    params[`dim.${query.dimKey.trim()}`] = query.dimVal.trim();
  }
  return `${API_BASE}/reports/export${buildQueryString(params)}`;
}

// ---------------------------------------------------------------------------
// User & Care Order Tracker API
// ---------------------------------------------------------------------------

export function searchTrackerQueue(query: TrackerQueueQuery = {}): Promise<QueueSearchResponse> {
  const trimmedMilestone = query.milestone?.trim() || undefined;
  const rawMilestoneStatus = query.milestoneStatus?.trim();
  const normalizedMilestoneStatus =
    rawMilestoneStatus &&
    rawMilestoneStatus.toUpperCase() !== 'ANY' &&
    rawMilestoneStatus.toUpperCase() !== 'ALL'
      ? rawMilestoneStatus
      : undefined;

  const params: Record<string, string | number | boolean | undefined> = {
    q: query.q?.trim() || undefined,
    status: query.status,
    orderFamily: query.orderFamily,
    orderType: query.orderType,
    itemType: query.itemType,
    accountType: query.accountType,
    channel: query.channel,
    region: query.region,
    hasActiveFallout: query.hasActiveFallout,
    errorCode: query.errorCode?.trim() || undefined,
    assignedQueue: query.assignedQueue?.trim() || undefined,
    customerId: query.customerId?.trim() || undefined,
    milestone: trimmedMilestone,
    milestoneStatus: normalizedMilestoneStatus,
    journeyRole: query.journeyRole,
    from: query.from,
    to: query.to,
    sortBy: query.sortBy,
    limit: query.limit ?? 50,
    offset: query.offset ?? 0,
  };
  if (query.dimKey && query.dimKey.trim() && query.dimVal && query.dimVal.trim()) {
    params[`dim.${query.dimKey.trim()}`] = query.dimVal.trim();
  }
  return fetchJson<QueueSearchResponse>(`${API_BASE}/journeys${buildQueryString(params)}`);
}

export function getTimelineHistogram(query: {
  journeyRole?: JourneyScopeParam;
  orderFamily?: string;
  orderType?: string;
  itemType?: string;
  accountType?: string;
  channel?: string;
  region?: string;
  from?: string;
  to?: string;
} = {}): Promise<TimelineHistogramResponse> {
  return fetchJson<TimelineHistogramResponse>(
    `${API_BASE}/journeys/histogram${buildQueryString(query)}`,
  );
}

export function getAnalyticsFacets(refresh = false): Promise<AnalyticsFacetsResponse> {
  return cachedRead(
    facetsReadCache,
    FACETS_CACHE_TTL_MS,
    () =>
      fetchJson<AnalyticsFacetsResponse>(
        `${API_BASE}/analytics/facets${buildQueryString({ refresh: refresh ? true : undefined })}`,
      ),
    refresh,
  );
}

export function getSliceBreakdown(query: SliceBreakdownQuery): Promise<SliceBreakdownResponse> {
  const params: Record<string, string | number | undefined> = {
    groupBy: query.groupBy,
    from: query.from,
    to: query.to,
    hours: query.hours,
    orderFamily: query.orderFamily,
    orderType: query.orderType,
    itemType: query.itemType,
    accountType: query.accountType,
    channel: query.channel,
    region: query.region,
    status: query.status,
    limit: query.limit ?? 50,
    journeyRole: query.journeyRole,
  };
  if (query.dimKey && query.dimKey.trim() && query.dimVal && query.dimVal.trim()) {
    params[`dim.${query.dimKey.trim()}`] = query.dimVal.trim();
  }
  return fetchJson<SliceBreakdownResponse>(
    `${API_BASE}/analytics/slice-breakdown${buildQueryString(params)}`,
  );
}

export function getCustomerJourneys(customerId: string): Promise<CustomerJourneyResponse> {
  return fetchJson<CustomerJourneyResponse>(
    `${API_BASE}/customers/${encodeURIComponent(customerId)}?view=journeys`,
  );
}

/** Fallout work queue: individual fallouts with order context (open + oldest first by default). */
export function getFalloutWorkQueue(query: {
  status?: 'OPEN' | 'RESOLVED' | 'ALL';
  queue?: string;
  errorCode?: string;
  journeyRole?: JourneyScopeParam;
  orderType?: string;
  q?: string;
  sort?: 'oldest' | 'newest';
  limit?: number;
  offset?: number;
  statsDays?: number;
} = {}): Promise<FalloutWorkQueueResponse> {
  // buildQueryString drops 'ALL', but this endpoint defaults status to OPEN: send the status explicitly.
  const { status, ...rest } = query;
  const qs = buildQueryString(rest);
  const statusPart = status ? `status=${status}` : '';
  const full = statusPart ? (qs ? `${qs}&${statusPart}` : `?${statusPart}`) : qs;
  return fetchJson<FalloutWorkQueueResponse>(`${API_BASE}/fallouts${full}`);
}

/** Customer journey for any member key (order, line item, or companion such as INS-77301). */
export function getJourney(entityKey: string): Promise<JourneyResponse> {
  return fetchJson<JourneyResponse>(`${API_BASE}/journeys/${encodeURIComponent(entityKey)}`);
}

export function getCustomerOrders(customerId: string): Promise<CustomerOrdersResponse> {
  return fetchJson<CustomerOrdersResponse>(
    `${API_BASE}/customers/${encodeURIComponent(customerId)}`,
  );
}

export function listPublicTrackerBlueprints(): Promise<JourneyBlueprintRecord[]> {
  return cachedRead(blueprintsReadCache, BLUEPRINTS_CACHE_TTL_MS, () =>
    fetchJson<JourneyBlueprintRecord[]>(`${API_BASE}/workflows`),
  );
}

export function getEntityTimeline(
  entityKey: string,
  includeNoise = false,
  rawLimit = 200,
): Promise<EntityTimelineResponse> {
  return fetchJson<EntityTimelineResponse>(
    `${API_BASE}/journeys/${encodeURIComponent(entityKey)}${buildQueryString({
      view: 'timeline',
      includeNoise,
      rawLimit,
    })}`,
  );
}

// ---------------------------------------------------------------------------
// Admin Config Studio API
// ---------------------------------------------------------------------------

export interface BlueprintMutationResponse {
  blueprintId: string;
  active: boolean;
  deleted: boolean;
  affectedVersions: number;
  published: boolean;
  bundleVersion: number | null;
  blueprint: JourneyBlueprintRecord | null;
}

export function listOrderFamilies(): Promise<OrderFamilyRecord[]> {
  return fetchJson<OrderFamilyRecord[]>(`${API_BASE}/admin/order-families`);
}

export async function upsertOrderFamily(request: {
  orderType: string;
  orderFamily: string;
  description?: string | null;
}): Promise<OrderFamilyRecord> {
  const res = await fetchJson<OrderFamilyRecord>(`${API_BASE}/admin/order-families`, {
    method: 'POST',
    body: JSON.stringify(request),
  });
  invalidateClientReadCaches();
  return res;
}

export async function deleteOrderFamily(
  orderType: string,
): Promise<{ orderType: string; deleted: boolean }> {
  const res = await fetchJson<{ orderType: string; deleted: boolean }>(
    `${API_BASE}/admin/order-families/${encodeURIComponent(orderType)}`,
    { method: 'DELETE' },
  );
  invalidateClientReadCaches();
  return res;
}

export function listAdapters(): Promise<EventAdapterRecord[]> {
  return fetchJson<EventAdapterRecord[]>(`${API_BASE}/admin/adapters`);
}

export async function createAdapterVersion(request: EventAdapterRequest): Promise<EventAdapterRecord> {
  const res = await fetchJson<EventAdapterRecord>(`${API_BASE}/admin/adapters`, {
    method: 'POST',
    body: JSON.stringify(request),
  });
  invalidateClientReadCaches();
  return res;
}

export function listTemplates(): Promise<MilestoneTemplateRecord[]> {
  return fetchJson<MilestoneTemplateRecord[]>(`${API_BASE}/admin/templates`);
}

export async function createTemplateVersion(
  request: MilestoneTemplateRequest,
): Promise<MilestoneTemplateRecord> {
  const res = await fetchJson<MilestoneTemplateRecord>(`${API_BASE}/admin/templates`, {
    method: 'POST',
    body: JSON.stringify(request),
  });
  invalidateClientReadCaches();
  return res;
}

export function listBlueprints(includeDisabled = false): Promise<JourneyBlueprintRecord[]> {
  return fetchJson<JourneyBlueprintRecord[]>(
    `${API_BASE}/admin/blueprints${includeDisabled ? '?includeDisabled=true' : ''}`,
  );
}

export async function createBlueprintVersion(
  request: JourneyBlueprintRequest,
): Promise<JourneyBlueprintRecord> {
  const res = await fetchJson<JourneyBlueprintRecord>(`${API_BASE}/admin/blueprints`, {
    method: 'POST',
    body: JSON.stringify(request),
  });
  invalidateClientReadCaches();
  return res;
}

export async function setBlueprintStatus(
  blueprintId: string,
  active: boolean,
  publish = true,
): Promise<BlueprintMutationResponse> {
  const res = await fetchJson<BlueprintMutationResponse>(
    `${API_BASE}/admin/blueprints/${encodeURIComponent(blueprintId)}/status`,
    {
      method: 'PATCH',
      body: JSON.stringify({ active, publish }),
    },
  );
  invalidateClientReadCaches();
  return res;
}

export async function deleteBlueprint(
  blueprintId: string,
  publish = true,
): Promise<BlueprintMutationResponse> {
  const res = await fetchJson<BlueprintMutationResponse>(
    `${API_BASE}/admin/blueprints/${encodeURIComponent(blueprintId)}?publish=${publish}`,
    { method: 'DELETE' },
  );
  invalidateClientReadCaches();
  return res;
}

export function searchNestedJson(request: JsonSearchRequest): Promise<JsonSearchResponse> {
  return fetchJson<JsonSearchResponse>(`${API_BASE}/admin/json/search`, {
    method: 'POST',
    body: JSON.stringify(request),
  });
}

export function dryRunConfig(request: DryRunRequest): Promise<DryRunResponse> {
  return fetchJson<DryRunResponse>(`${API_BASE}/admin/configs/dry-run`, {
    method: 'POST',
    body: JSON.stringify(request),
  });
}

/** URL of the active studio configuration as YAML (ADMIN), to commit back to config/ in git. */
export function configExportUrl(): string {
  return `${API_BASE}/admin/configs/export`;
}

export async function publishConfigs(publishedBy = 'admin-ui'): Promise<PublishResponse> {
  const res = await fetchJson<PublishResponse>(
    `${API_BASE}/admin/configs/publish${buildQueryString({ publishedBy })}`,
    { method: 'POST' },
  );
  invalidateClientReadCaches();
  return res;
}

export function listPublishHistory(limit = 10): Promise<PublishResponse[]> {
  return fetchJson<PublishResponse[]>(
    `${API_BASE}/admin/configs/publish/history${buildQueryString({ limit })}`,
  );
}


// ---------------------------------------------------------------------------
// Phase 2: Incident Clustering & Microsoft Teams Notifications API
// ---------------------------------------------------------------------------

export function listIncidents(activeOnly = true, limit = 20): Promise<IncidentDto[]> {
  return fetchJson<IncidentDto[]>(
    `${API_BASE}/incidents${buildQueryString({ activeOnly, limit })}`,
  );
}

export function evaluateIncidentsNow(): Promise<ClusterScanSummary> {
  return fetchJson<ClusterScanSummary>(`${API_BASE}/incidents/evaluate`, {
    method: 'POST',
  });
}

export function acknowledgeIncident(incidentId: string): Promise<IncidentDto> {
  return fetchJson<IncidentDto>(
    `${API_BASE}/incidents/${encodeURIComponent(incidentId)}/acknowledge`,
    { method: 'POST' },
  );
}

export function resolveIncident(incidentId: string): Promise<IncidentDto> {
  return fetchJson<IncidentDto>(
    `${API_BASE}/incidents/${encodeURIComponent(incidentId)}/resolve`,
    { method: 'POST' },
  );
}

export function simulateIncidentCluster(body?: {
  templateId?: string;
  errorCode?: string;
  orderType?: string;
  impactedCount?: number;
  sampleEntityKeys?: string[];
}): Promise<IncidentDto> {
  return fetchJson<IncidentDto>(`${API_BASE}/incidents/simulate`, {
    method: 'POST',
    body: JSON.stringify(body ?? {}),
  });
}

export function listAlertChannels(): Promise<NotificationChannelDto[]> {
  return fetchJson<NotificationChannelDto[]>(`${API_BASE}/alerts/channels`);
}

export function saveAlertChannel(body: {
  channelId?: string;
  name: string;
  channelType?: 'TEAMS_WEBHOOK' | 'GENERIC_WEBHOOK';
  webhookUrl: string;
  config?: Record<string, unknown>;
  enabled?: boolean;
}): Promise<NotificationChannelDto> {
  // The console never returns a stored webhook URL (only a masked one): leave it out to keep the stored URL.
  const channelId = body.channelId?.trim() || `teams-${Math.random().toString(36).slice(2, 10)}`;
  const webhookUrl = body.webhookUrl && !body.webhookUrl.endsWith('/****') ? body.webhookUrl : undefined;
  return fetchJson<NotificationChannelDto>(`${API_BASE}/alerts/channels/${encodeURIComponent(channelId)}`, {
    method: 'PUT',
    body: JSON.stringify({ ...body, channelId, webhookUrl }),
  });
}

export function deleteAlertChannel(channelId: string): Promise<{ deleted: boolean }> {
  return fetchJson<{ deleted: boolean }>(
    `${API_BASE}/alerts/channels/${encodeURIComponent(channelId)}`,
    { method: 'DELETE' },
  );
}

export async function sendTestAlertChannel(channelId: string): Promise<AlertDeliveryDto> {
  const outcomes = await fetchJson<AlertDeliveryDto[]>(`${API_BASE}/alerts/test`, {
    method: 'POST',
    body: JSON.stringify({ channelId }),
  });
  return outcomes[0];
}

export function listAlertRules(): Promise<AlertRoutingRuleDto[]> {
  return fetchJson<AlertRoutingRuleDto[]>(`${API_BASE}/alerts/rules`);
}

export function saveAlertRule(body: {
  ruleId?: string;
  name: string;
  priority?: number;
  match?: Record<string, unknown>;
  channelIds: string[];
  dedupeWindowMinutes?: number;
  quietHours?: Record<string, unknown>;
  enabled?: boolean;
}): Promise<AlertRoutingRuleDto> {
  const ruleId = body.ruleId?.trim() || `rule-${Math.random().toString(36).slice(2, 10)}`;
  return fetchJson<AlertRoutingRuleDto>(`${API_BASE}/alerts/rules/${encodeURIComponent(ruleId)}`, {
    method: 'PUT',
    body: JSON.stringify({ ...body, ruleId }),
  });
}

export function deleteAlertRule(ruleId: string): Promise<{ deleted: boolean }> {
  return fetchJson<{ deleted: boolean }>(
    `${API_BASE}/alerts/rules/${encodeURIComponent(ruleId)}`,
    { method: 'DELETE' },
  );
}

export function listAlertDeliveries(limit = 50): Promise<AlertDeliveryDto[]> {
  return fetchJson<AlertDeliveryDto[]>(
    `${API_BASE}/alerts/deliveries${buildQueryString({ limit })}`,
  );
}

export function simulateOrderAlert(body: {
  entityKey: string;
  customerId?: string;
  orderType?: string;
  itemType?: string;
  accountType?: string;
  milestoneId?: string;
  templateId?: string;
  displayName?: string;
  severity?: string;
  status?: string;
  errorCode?: string;
  assignedQueue?: string;
  message?: string;
}): Promise<AlertDeliveryDto[]> {
  return fetchJson<AlertDeliveryDto[]>(`${API_BASE}/alerts/test`, {
    method: 'POST',
    body: JSON.stringify(body),
  });
}

// ---------------------------------------------------------------------------
// Real HTTP/2 SSE Subscription Helpers (EventSource)
// ---------------------------------------------------------------------------

/**
 * All named SSE events emitted by SseHub / Stage3MilestoneEngineFunction.
 * Browser EventSource only triggers `onmessage` for unnamed events, so we bind
 * explicit listeners for every named event type emitted by Flink & Spring Boot.
 */
const SSE_DELTA_EVENT_NAMES = [
  'ui-delta',
  'MILESTONE_UPDATED',
  'JEOPARDY_ALERT',
  'ENTITY_CREATED',
  'ENTITY_UPDATED',
  'ENTITY_CANCELLED',
  'FALLOUT_UPDATED',
  'FALLOUT_OPENED',
  'FALLOUT_RESOLVED',
  'SLA_CLOCK_PAUSED',
  'SLA_CLOCK_RESUMED',
  'SLA_WARNING',
  'SLA_JEOPARDY',
  'SLA_BREACHED',
  'CONFIG_APPLIED',
] as const;

export interface SseSubscription {
  close: () => void;
}

function createSseSubscription(
  url: string,
  onDelta: (event: UiDeltaEvent) => void,
  onStatusChange?: (state: SseConnectionState) => void,
): SseSubscription {
  onStatusChange?.('CONNECTING');
  const source = new EventSource(url);

  const handleParsed = (ev: Event) => {
    const msg = ev as MessageEvent<string>;
    if (!msg.data) {
      return;
    }
    try {
      const parsed = JSON.parse(msg.data) as UiDeltaEvent;
      onDelta(parsed);
    } catch {
      // Ignore non-JSON heartbeat or keepalive messages
    }
  };

  source.onopen = () => {
    onStatusChange?.('LIVE');
  };

  source.addEventListener('connected', () => {
    onStatusChange?.('LIVE');
  });

  source.onmessage = handleParsed;

  for (const eventName of SSE_DELTA_EVENT_NAMES) {
    source.addEventListener(eventName, handleParsed);
  }

  source.onerror = () => {
    if (source.readyState === EventSource.CLOSED) {
      onStatusChange?.('CLOSED');
    } else {
      onStatusChange?.('RECONNECTING');
    }
  };

  return {
    close: () => {
      source.close();
      onStatusChange?.('CLOSED');
    },
  };
}

export function subscribeOpsAlerts(
  onDelta: (event: UiDeltaEvent) => void,
  onStatusChange?: (state: SseConnectionState) => void,
): SseSubscription {
  return createSseSubscription(`${API_BASE}/stream?opsAlerts=true`, onDelta, onStatusChange);
}

export function subscribeCustomer(
  customerId: string,
  onDelta: (event: UiDeltaEvent) => void,
  onStatusChange?: (state: SseConnectionState) => void,
): SseSubscription {
  return createSseSubscription(
    `${API_BASE}/stream?customerId=${encodeURIComponent(customerId)}`,
    onDelta,
    onStatusChange,
  );
}

export function subscribeEntity(
  entityKey: string,
  onDelta: (event: UiDeltaEvent) => void,
  onStatusChange?: (state: SseConnectionState) => void,
): SseSubscription {
  return createSseSubscription(
    `${API_BASE}/stream?entityKey=${encodeURIComponent(entityKey)}`,
    onDelta,
    onStatusChange,
  );
}

// ---------------------------------------------------------------- fallout routing (admin) + ownership moves (signed in)

const ROUTING = `${API_BASE}/routing`;

export function getFalloutRouting(): Promise<FalloutRoutingOverview> {
  return fetchJson<FalloutRoutingOverview>(ROUTING);
}

export function createFalloutTeam(body: { teamId: string; displayName: string; description?: string | null; active?: boolean }): Promise<FalloutTeam> {
  return fetchJson<FalloutTeam>(`${API_BASE}/teams/${encodeURIComponent(body.teamId)}`, { method: 'PUT', body: JSON.stringify(body) });
}

export function updateFalloutTeam(
  teamId: string,
  body: { displayName?: string; description?: string | null; active?: boolean },
): Promise<FalloutTeam> {
  return fetchJson<FalloutTeam>(`${API_BASE}/teams/${encodeURIComponent(teamId)}`, { method: 'PUT', body: JSON.stringify(body) });
}

export function createFalloutRule(body: { templateId: string; errorCode?: string | null; teamId: string }): Promise<FalloutRuleChangeResult> {
  return fetchJson<FalloutRuleChangeResult>(`${ROUTING}/rules/new`, { method: 'PUT', body: JSON.stringify(body) });
}

export function updateFalloutRule(
  ruleId: number,
  body: { templateId: string; errorCode?: string | null; teamId: string },
): Promise<FalloutRuleChangeResult> {
  return fetchJson<FalloutRuleChangeResult>(`${ROUTING}/rules/${ruleId}`, { method: 'PUT', body: JSON.stringify(body) });
}

export function deleteFalloutRule(ruleId: number): Promise<{ deleted: number; movedOpenFallouts: number }> {
  return fetchJson(`${ROUTING}/rules/${ruleId}`, { method: 'DELETE' });
}

export function getActiveFalloutTeams(): Promise<FalloutTeam[]> {
  return fetchJson<FalloutTeam[]>(`${API_BASE}/teams`);
}

export function getFalloutAssignment(falloutId: string): Promise<FalloutAssignment> {
  return fetchJson<FalloutAssignment>(`${API_BASE}/fallouts/${encodeURIComponent(falloutId)}`);
}

export function moveFallout(falloutId: string, teamId: string, reason: string): Promise<FalloutAssignment> {
  return fetchJson<FalloutAssignment>(`${API_BASE}/fallouts/${encodeURIComponent(falloutId)}/move`, {
    method: 'POST',
    body: JSON.stringify({ teamId, reason }),
  });
}

export function clearFalloutMove(falloutId: string, reason: string): Promise<FalloutAssignment> {
  return fetchJson<FalloutAssignment>(`${API_BASE}/fallouts/${encodeURIComponent(falloutId)}/move`, {
    method: 'POST',
    body: JSON.stringify({ teamId: null, reason }),
  });
}


// ---------------------------------------------------------------------------
// Attention & anomalies (spec 005, batch B2)
// ---------------------------------------------------------------------------

/** The Overview tiles, live from MongoDB (005/FR-079). Same filters as the exec summary. */
export function getOverviewKpis(params: {
  journeyRole?: string;
  from?: string;
  to?: string;
  orderFamily?: string;
  orderType?: string;
  itemType?: string;
  accountType?: string;
  channel?: string;
  region?: string;
}): Promise<OverviewKpis> {
  return fetchJson<OverviewKpis>(`${API_BASE}/overview/kpis${buildQueryString(params)}`);
}

/** Live counts of milestones breached and still open, from MongoDB (005/FR-076). */
export function getOpenBreaches(): Promise<OpenBreachesResponse> {
  return fetchJson<OpenBreachesResponse>(`${API_BASE}/breaches/open`);
}

/** Admin System health: pipeline and configuration checks (005/FR-078). */
export function getSystemHealth(): Promise<AttentionResponse> {
  return fetchJson<AttentionResponse>(`${API_BASE}/system-health`);
}

export function getAttention(): Promise<AttentionResponse> {
  return fetchJson<AttentionResponse>(`${API_BASE}/attention`);
}

export function acknowledgeAnomaly(anomalyId: string): Promise<AnomalyDto> {
  return fetchJson<AnomalyDto>(`${API_BASE}/anomalies/${encodeURIComponent(anomalyId)}/acknowledge`, { method: 'POST' });
}

export function listAnomalyRules(): Promise<AnomalyRulesResponse> {
  return fetchJson<AnomalyRulesResponse>(`${API_BASE}/admin/anomaly-rules`);
}

export function saveAnomalyRule(rule: Partial<AnomalyRuleDto> & { ruleId: string }): Promise<AnomalyRuleDto> {
  const { ruleId, kind, name, enabled, warnAt, highAt, params, filter } = rule;
  return fetchJson<AnomalyRuleDto>(`${API_BASE}/admin/anomaly-rules/${encodeURIComponent(ruleId)}`, {
    method: 'PUT',
    body: JSON.stringify({ kind, name, enabled, warnAt, highAt, params, filter }),
  });
}

export function deleteAnomalyRule(ruleId: string): Promise<{ ruleId: string; deleted: boolean }> {
  return fetchJson(`${API_BASE}/admin/anomaly-rules/${encodeURIComponent(ruleId)}`, { method: 'DELETE' });
}

export function runAnomalyScan(): Promise<{ rules: number; firing: number; opened: number; resolved: number; paged: number; errors: string[] }> {
  return fetchJson(`${API_BASE}/anomalies/scan`, { method: 'POST' });
}

// ---------------------------------------------------------------------------
// Replay and the order "why" (spec 006, batch A)
// ---------------------------------------------------------------------------

export type ReplayStatus =
  | 'DRY_RUN_REQUESTED'
  | 'DRY_RUNNING'
  | 'READY'
  | 'APPLY_REQUESTED'
  | 'APPLYING'
  | 'APPLIED'
  | 'FAILED';

export interface ReplayFilter {
  orderType?: string;
  blueprintId?: string;
  status?: string;
  breachedOnly?: boolean;
  createdFrom?: string;
  createdTo?: string;
}

export interface ReplaySummary {
  journeys?: number;
  changed?: number;
  unchanged?: number;
  refused?: number;
  breachesClosed?: number;
  breachesAdded?: number;
}

export interface ReplayJobDto {
  jobId: string;
  status: ReplayStatus;
  selection?: { orders?: string[]; filter?: ReplayFilter };
  maxJourneys?: number;
  /** the published configuration the dry-run used; apply refuses if a newer one was published since */
  bundleVersion?: number | null;
  requestedBy?: string;
  approvedBy?: string | null;
  dryRun?: ReplaySummary | null;
  applied?: ReplaySummary | null;
  error?: string | null;
  createdAt?: string;
  dryRunFinishedAt?: string | null;
  approvedAt?: string | null;
  finishedAt?: string | null;
}

export interface MilestoneSide {
  status?: string;
  completedAt?: string | number | null;
  breachAt?: string | number | null;
  breached?: boolean;
}

export interface ReplayEntityDiff {
  entityKey: string;
  changed?: boolean;
  statusBefore?: string;
  statusAfter?: string;
  workflowBefore?: string;
  workflowAfter?: string;
  milestones?: Array<{ milestoneId: string; displayName?: string; changed?: boolean; before?: MilestoneSide; after?: MilestoneSide }>;
}

/** One journey's dry-run result, stored flat by the engine; {@code refused} carries the reason when it can't be replayed. */
export interface ReplayDiffDto {
  _id: string;
  jobId: string;
  journeyKey: string;
  changeType: 'CHANGED' | 'UNCHANGED' | 'REFUSED';
  changed?: boolean;
  refused?: string;
  breachesClosed?: number;
  breachesAdded?: number;
  entities?: ReplayEntityDiff[];
  applied?: boolean;
}

/** Builds the create body: order numbers (comma, space or newline separated) win over the filter; blanks dropped. */
export function replayRequestBody(ordersText: string, filter: ReplayFilter): { orders: string[] } | { filter: ReplayFilter } {
  const orders = Array.from(new Set(ordersText.split(/[\s,]+/).map((o) => o.trim()).filter(Boolean)));
  if (orders.length > 0) {
    return { orders };
  }
  const clean: ReplayFilter = {};
  for (const [k, v] of Object.entries(filter) as Array<[keyof ReplayFilter, unknown]>) {
    if (v === undefined || v === null || v === '' || v === false) continue;
    (clean as Record<string, unknown>)[k] = v;
  }
  if (Object.keys(clean).length === 0) {
    throw new Error('Enter order numbers or at least one filter');
  }
  return { filter: clean };
}

export function createReplayJob(body: { orders: string[] } | { filter: ReplayFilter }): Promise<ReplayJobDto> {
  return fetchJson<ReplayJobDto>(`${API_BASE}/replay-jobs`, { method: 'POST', body: JSON.stringify(body) });
}

export function listReplayJobs(limit = 30): Promise<ReplayJobDto[]> {
  return fetchJson<ReplayJobDto[]>(`${API_BASE}/replay-jobs?limit=${limit}`);
}

export function getReplayJob(jobId: string): Promise<ReplayJobDto> {
  return fetchJson<ReplayJobDto>(`${API_BASE}/replay-jobs/${encodeURIComponent(jobId)}`);
}

export function getReplayDiffs(jobId: string, changedOnly = true, limit = 200): Promise<ReplayDiffDto[]> {
  return fetchJson<ReplayDiffDto[]>(
    `${API_BASE}/replay-jobs/${encodeURIComponent(jobId)}/diffs?changedOnly=${changedOnly}&limit=${limit}`,
  );
}

export function applyReplayJob(jobId: string): Promise<ReplayJobDto> {
  return fetchJson<ReplayJobDto>(`${API_BASE}/replay-jobs/${encodeURIComponent(jobId)}/apply`, { method: 'POST' });
}

export interface ExplainMilestone {
  milestoneId: string;
  displayName?: string;
  status?: string;
  startedAt?: string | null;
  completedAt?: string | null;
  warningAt?: string | null;
  jeopardyAt?: string | null;
  breachAt?: string | null;
  startedBy?: string | null;
  completedBy?: string | null;
  dependsOn?: string[];
  slaSource?: string | null;
  why: string;
}

export interface ExplainEvent {
  eventId: string;
  eventTime: string;
  receivedAt?: string | null;
  type: string;
  sourceTopic?: string | null;
  effects: Array<{
    entityKey?: string;
    change?: string;
    milestoneId?: string;
    milestoneStatus?: string;
    entityStatus?: string;
    falloutId?: string;
    falloutStatus?: string;
    alert?: boolean;
    paged?: boolean;
  }>;
}

export interface ExplainResponse {
  entityKey: string;
  journeyKey: string;
  status?: string;
  workflow?: string | null;
  whyNoWorkflow?: string | null;
  milestones: ExplainMilestone[];
  timeline: ExplainEvent[];
}

export function explainEntity(entityKey: string): Promise<ExplainResponse> {
  const journeyKey = entityKey.split(':')[0];
  return fetchJson<ExplainResponse>(
    `${API_BASE}/journeys/${encodeURIComponent(journeyKey)}/explain?entityKey=${encodeURIComponent(entityKey)}`,
  );
}

/** True while the engine still has work to do on the job (the screen keeps polling). */
export function replayInFlight(status: ReplayStatus): boolean {
  return status === 'DRY_RUN_REQUESTED' || status === 'DRY_RUNNING' || status === 'APPLY_REQUESTED' || status === 'APPLYING';
}
