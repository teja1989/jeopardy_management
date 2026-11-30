export type SseConnectionState = 'CONNECTING' | 'LIVE' | 'RECONNECTING' | 'CLOSED';

export interface ExecSummaryTotals {
  liveOpenCount: number;
  liveJeopardyCount: number;
  liveFalloutCount: number;
  liveBreachedCount: number;
  historicalEventCount: number;
  completedCount: number;
  breachedCount: number;
  falloutCount: number;
  slaCompliancePct: number;
}

export interface ExecSliceMetric {
  orderFamily: string;
  orderType: string;
  accountType: string;
  liveOpenCount: number;
  liveJeopardyCount: number;
  liveFalloutCount: number;
  liveBreachedCount: number;
  historicalEventCount: number;
  completedCount: number;
  breachedCount: number;
  falloutCount: number;
  slaCompliancePct: number;
  p50DurationMs: number;
  p90DurationMs: number;
}

export interface HourlyTrendPoint {
  hour: string;
  eventCount: number;
  completedCount: number;
  breachedCount: number;
  falloutCount: number;
  slaCompliancePct: number;
  p50DurationMs: number;
  p90DurationMs: number;
}

export interface ExecSummaryResponse {
  generatedAt: string;
  windowHours: number;
  querySource: string;
  clickhouseAvailable: boolean;
  clickhouseWarning: string | null;
  appliedFilters: Record<string, string>;
  totals: ExecSummaryTotals;
  slices: ExecSliceMetric[];
  hourlyTrend: HourlyTrendPoint[];
  /** CUSTOMER | COMPANION | ALL: which side of the customer-journey split the totals cover. */
  journeyScope?: JourneyScopeParam;
  /** Business-created companion orders, reported separately from customer orders (null when scope is COMPANION). */
  companionWorkload?: ExecSummaryTotals | null;
}

/** Customer orders vs companion workload split (ADR-013). */
export type JourneyScopeParam = 'CUSTOMER' | 'COMPANION' | 'ALL';

export interface BottleneckItem {
  domain: string;
  templateId: string;
  errorCode: string;
  orderType: string;
  eventCount: number;
  breachedCount: number;
  avgRetryCount: number;
  p90DurationMs: number;
  uniqueEntities: number;
}

export interface ErrorStormPoint {
  bucket5m: string;
  eventCount: number;
  breachedCount: number;
  uniqueEntities: number;
}

export interface FalloutQueueMetric {
  assignedQueue: string;
  errorCode: string;
  liveOpenFallouts: number;
  oldestOpenAt: string | null;
  historicalFalloutEvents: number;
  avgMttrMs: number;
  p90MttrMs: number;
}

export interface FalloutRecoveryItem {
  falloutId: string;
  entityKey: string;
  errorCode: string;
  assignedQueue: string;
  resolutionAction: string | null;
  resolvedAt: string | null;
  mttrMs: number | null;
  entityStatus: string;
  recoveryState: 'OPEN' | 'AWAITING_PROGRESS' | 'STALLED' | 'RECOVERED' | string;
  occurrenceCount?: number;
  repeatFallout?: boolean;
  previousFalloutId?: string | null;
}

export interface FalloutRecoverySummary {
  openFallouts: number;
  repeatFallouts?: number;
  awaitingProgress: number;
  stalledAfterResolution: number;
  recoveredAndMoving: number;
  recentRecoveries: FalloutRecoveryItem[];
}

export interface DevOpsBottlenecksResponse {
  generatedAt: string;
  windowHours: number;
  querySource: string;
  clickhouseAvailable: boolean;
  clickhouseWarning: string | null;
  appliedFilters: Record<string, string>;
  bottlenecks: BottleneckItem[];
  errorStorm5m: ErrorStormPoint[];
  falloutQueues: FalloutQueueMetric[];
  falloutRecovery?: FalloutRecoverySummary;
}

export interface MatchedMilestoneDto {
  milestoneId: string;
  templateId: string;
  displayName: string;
  status: string;
  slaBreachAt?: string | null;
  lastErrorCode?: string | null;
  /** 004/FR-046: BREACHED_OPEN, COMPLETED_LATE, or null when not breached */
  slaOutcome?: 'BREACHED_OPEN' | 'COMPLETED_LATE' | null;
  /** how long after its breach deadline it completed (completed late only) */
  lateByMs?: number | null;
  health?: Health | null;
}

/** 004/FR-049: the health users see. A fallout is shown beside it, never instead of it. */
export type Health = 'ON_TRACK' | 'AT_RISK' | 'BREACHED' | 'COMPLETED' | 'NOT_STARTED' | 'SKIPPED';

export interface EntitySummaryDto {
  entityKey: string;
  createdAt: string | null;
  entityLevel: string;
  orderFamily: string | null;
  orderType: string | null;
  itemType: string | null;
  parentEntityKey: string | null;
  customerId: string | null;
  subscriberId: string | null;
  accountType: string | null;
  channel: string | null;
  region: string | null;
  journeyId: string | null;
  blueprintId: string | null;
  blueprintVersion: number | null;
  status: string;
  jeopardySeverity: string | null;
  hasActiveFallout: boolean;
  predictedP50At: string | null;
  predictedP90At: string | null;
  breachProbability: number | null;
  attributes: Record<string, unknown> | null;
  lastEventTime: string | null;
  updatedAt: string | null;
  closedAt: string | null;
  matchedMilestone?: MatchedMilestoneDto | null;
  /** 004/FR-049: one of the four states (or NOT_STARTED / SKIPPED); a fallout never changes it */
  health?: Health | null;
  /** 005/FR-082: the whole customer order's health, the same on each of its records (as the Overview counts it) */
  orderHealth?: Health | null;
}

export interface QueueSearchResponse {
  items: EntitySummaryDto[];
  totalCount: number;
  limit: number;
  offset: number;
  queryMs?: number;
  from?: string | null;
  to?: string | null;
  /** 005/FR-083: more matched than totalCount; counts stop at 10,000 */
  totalCapped?: boolean;
}

export interface TimelineHistogramBucket {
  bucketStart: string;
  bucketEnd: string;
  totalCount: number;
  completedCount: number;
  attentionCount: number;
  falloutCount: number;
}

export interface TimelineHistogramResponse {
  from: string;
  to: string;
  granularity: 'hour' | 'day';
  queryMs: number;
  totalOrders: number;
  buckets: TimelineHistogramBucket[];
}

export interface DimensionDescriptor {
  id: string;
  label: string;
  source: 'native' | 'attr' | string;
  distinctCount: number;
  sampleValues: string[];
}

export interface MilestoneFacet {
  templateId: string;
  displayName: string;
  domain: string;
  activeCount: number;
  totalCount: number;
}

export interface AnalyticsFacetsResponse {
  generatedAt: string;
  queryMs: number;
  orderFamilies: string[];
  orderTypes: string[];
  itemTypes: string[];
  accountTypes: string[];
  channels: string[];
  regions: string[];
  statuses: string[];
  customAttributeKeys: string[];
  availableDimensions?: DimensionDescriptor[];
  milestones?: MilestoneFacet[];
}

export interface SliceBreakdownRow {
  sliceKey: string;
  totalOrders: number;
  liveOpenCount: number;
  completedCount: number;
  atRiskCount: number;
  falloutCount: number;
  breachedCount: number;
  sharePct: number;
  slaAttainmentPct: number;
  p50DurationMs: number;
  p90DurationMs: number;
}

export interface SliceBreakdownResponse {
  generatedAt: string;
  groupBy: string;
  from: string;
  to: string;
  queryMs: number;
  querySource: string;
  clickhouseEnriched: boolean;
  appliedFilters: Record<string, string>;
  totals: {
    totalOrders: number;
    liveOpenCount: number;
    completedCount: number;
    atRiskCount: number;
    falloutCount: number;
    breachedCount: number;
    slaAttainmentPct: number;
  };
  slices: SliceBreakdownRow[];
}

export interface EntityRelationshipDto {
  sourceEntityKey: string;
  targetEntityKey: string;
  relationType: string;
  slaCoupling: string | null;
  journeyId: string | null;
  discoveredAt: string | null;
}

export interface FalloutDto {
  falloutId: string;
  createdAt: string | null;
  entityKey: string;
  entityLevel: string | null;
  milestoneId: string | null;
  templateId: string | null;
  processInstanceId: string | null;
  parentProcessInstanceId: string | null;
  failedActivityId: string | null;
  errorCode: string | null;
  falloutStatus: string;
  assignedGroup: string | null;
  resolutionAction: string | null;
  openedAt: string | null;
  resolvedAt: string | null;
  mttrMs: number | null;
  details: Record<string, unknown> | null;
  updatedAt: string | null;
}

export interface JourneyGroup {
  journeyId: string;
  customerImpact: string;
  entityCount: number;
  activeFalloutCount: number;
  jeopardyEntityCount: number;
  entities: EntitySummaryDto[];
  relationships: EntityRelationshipDto[];
  fallouts: FalloutDto[];
}

export interface CustomerJourneyResponse {
  customerId: string;
  customerImpact: string;
  totalEntities: number;
  totalActiveFallouts: number;
  journeys: JourneyGroup[];
}

export interface CustomerOrderCard {
  orderId: string;
  primaryEntityKey: string;
  orderType: string | null;
  orderFamily: string | null;
  status: string;
  hasActiveFallout: boolean;
  lineItemCount: number;
  linkedCompanionCount: number;
  channel: string | null;
  createdAt: string | null;
  lastEventTime: string | null;
  predictedP50At: string | null;
  itemTypes: string[];
  isCompanionOrder: boolean;
}

export interface CustomerOrdersResponse {
  accountId: string;
  accountType: string | null;
  totalOrders: number;
  activeOrders: number;
  ordersNeedingAttention: number;
  activeFallouts: number;
  orders: CustomerOrderCard[];
}

export interface MilestoneDto {
  entityKey: string;
  milestoneId: string;
  createdAt: string | null;
  templateId: string;
  displayName: string;
  sequenceNo: number;
  status: string;
  startedAt: string | null;
  completedAt: string | null;
  pausedAt: string | null;
  pausedDurationMs: number;
  slaWarningAt: string | null;
  slaJeopardyAt: string | null;
  slaBreachAt: string | null;
  predictedP50At: string | null;
  predictedP90At: string | null;
  hardMinMs: number | null;
  hardMaxMs: number | null;
  retryCount: number;
  lastErrorCode: string | null;
  lastEventTime: string | null;
  updatedAt: string | null;
  /** BREACHED_OPEN, COMPLETED_LATE or null (004/FR-046) */
  slaOutcome?: 'BREACHED_OPEN' | 'COMPLETED_LATE' | null;
  lateByMs?: number | null;
  /** 004/FR-049 */
  health?: Health | null;
}

export interface JeopardyCaseDto {
  caseId: string;
  createdAt: string | null;
  entityKey: string;
  milestoneId: string | null;
  templateId: string | null;
  severity: string;
  reasonCode: string | null;
  status: string;
  assignedTo: string | null;
  openedAt: string | null;
  resolvedAt: string | null;
  metadata: Record<string, unknown> | null;
}

export interface RawEventDto {
  eventId: string;
  eventTime: string | null;
  ingestTime: string | null;
  sourceTopic: string | null;
  sourceDomain: string | null;
  entityKey: string | null;
  orderId: string | null;
  customerId: string | null;
  processInstanceId: string | null;
  parentProcessInstanceId: string | null;
  eventType: string | null;
  noise: boolean;
  errorCode: string | null;
  payloadJson: string | null;
}

export interface OrderItemTrackSummary {
  domain: string;
  label: string;
  status: string;
  completedSteps: number;
  totalSteps: number;
  currentStepName: string | null;
  lastErrorCode: string | null;
  assignedQueue: string | null;
}

export interface OrderItemTrackOverviewDto {
  entityKey: string;
  entityLevel: string;
  orderType: string | null;
  itemType: string | null;
  displayTitle: string;
  fulfillmentType: 'SHIP_TO_HOME' | 'IN_STORE_PICKUP' | 'DIGITAL' | 'COMPANION' | 'ORDER' | string;
  fulfillmentLabel: string;
  storeLocation: string | null;
  status: string;
  hasActiveFallout: boolean;
  completedSteps: number;
  totalSteps: number;
  currentStepName: string | null;
  predictedP50At: string | null;
  closedAt: string | null;
  tracks: OrderItemTrackSummary[];
  linkedCompanionKeys: string[];
  /** 004/FR-049 */
  health?: Health | null;
}

export interface EntityTimelineResponse {
  entity: EntitySummaryDto;
  milestones: MilestoneDto[];
  fallouts: FalloutDto[];
  jeopardyCases: JeopardyCaseDto[];
  relationships: EntityRelationshipDto[];
  rawEvents: RawEventDto[];
  includeNoise: boolean;
  rawEventsAvailable: boolean;
  rawEventsWarning: string | null;
  orderEntities?: EntitySummaryDto[];
  itemOverviews?: OrderItemTrackOverviewDto[];
}

// ---------------------------------------------------------------------------
// Admin Config Studio DTOs
// ---------------------------------------------------------------------------

export interface OrderFamilyRecord {
  orderType: string;
  orderFamily: string;
  description: string | null;
  updatedAt: string | null;
}

export interface EventAdapterRecord {
  adapterId: string;
  version: number;
  sourceTopic: string;
  active: boolean;
  definition: Record<string, unknown>;
  createdBy: string | null;
  createdAt: string | null;
}

export interface EventAdapterRequest {
  adapterId: string;
  sourceTopic: string;
  definition: Record<string, unknown>;
  createdBy?: string;
}

export interface TriggerPredicateConfig {
  path: string;
  op: 'EQ' | 'IN' | 'CONTAINS' | 'EXISTS' | string;
  value?: string;
  values?: string[];
}

export interface TriggerRuleConfig {
  sourceTopic: string;
  eventType?: string;
  predicate?: TriggerPredicateConfig;
}

export interface SegmentSlaRuleConfig {
  match: Record<string, string>;
  expected?: string;
  warning?: string;
  jeopardy?: string;
  hardMin?: string;
  hardMax?: string;
}

export interface CrossOrderPolicyConfig {
  triggerPhase: 'ON_ENTITY_STARTED' | 'ON_ENTITY_COMPLETED' | string;
  action: 'PAUSE_PARENT_MILESTONE' | 'RESUME_PARENT_MILESTONE' | 'PAUSE_SLA_CLOCK' | 'RESUME_SLA_CLOCK' | string;
  targetRelationship: string;
  targetTemplateId?: string;
  signalTopic?: string;
  reason?: string;
}

export interface MilestoneTemplateRecord {
  templateId: string;
  version: number;
  defaultDisplayName: string;
  domain: string;
  active: boolean;
  definition: Record<string, unknown>;
  createdBy: string | null;
  createdAt: string | null;
}

export interface MilestoneTemplateRequest {
  templateId: string;
  defaultDisplayName: string;
  domain: string;
  definition: Record<string, unknown>;
  createdBy?: string;
}

export interface SlaOverrideConfig {
  mode?: string;
  modelId?: string;
  hardMin?: string;
  expected?: string;
  fallbackExpected?: string;
  warning?: string;
  jeopardy?: string;
  hardMax?: string;
  warningPct?: number;
  jeopardyPct?: number;
  rightCensoredSurvival?: boolean;
  segmentSlaFallbacks?: SegmentSlaRuleConfig[];
  /** UI-only: SLA keys this editor does not model, preserved verbatim on save. */
  extra?: Record<string, unknown>;
  /** UI-only: thresholds are % of the predicted ETA (warningPct/jeopardyPct) rather than fixed durations. */
  usesPctThresholds?: boolean;
}

export interface BlueprintStepDefinition {
  stepId: string;
  useTemplate: string;
  displayName: string;
  dependsOn?: string[];
  slaOverride?: SlaOverrideConfig;
  [key: string]: unknown;
}

export interface JourneyBlueprintRecord {
  blueprintId: string;
  version: number;
  entityLevel: string;
  orderType: string;
  itemType: string | null;
  active: boolean;
  definition: Record<string, unknown>;
  createdBy: string | null;
  createdAt: string | null;
}

export interface JourneyBlueprintRequest {
  blueprintId: string;
  entityLevel: string;
  orderType: string;
  itemType?: string | null;
  definition: Record<string, unknown>;
  createdBy?: string;
}

export interface JsonSearchRequest {
  payload?: unknown;
  rawJson?: string;
  query: string;
}

export interface JsonSearchMatch {
  concretePath: string;
  wildcardPath: string;
  key: string;
  valuePreview: string;
  valueType: string;
  depth: number;
  matched: boolean;
}

export interface JsonSearchResponse {
  query: string;
  totalNodes: number;
  matchedCount: number;
  matches: JsonSearchMatch[];
}

export interface DryRunRuleBinding {
  role: string;
  path?: string | null;
  forEach?: string | null;
  entityLevel?: string | null;
  entityKeyTemplate?: string | null;
  whenPathExists?: string | null;
  orderTypePath?: string | null;
  orderTypeLiteral?: string | null;
  itemTypePath?: string | null;
  itemTypeLiteral?: string | null;
  statusPath?: string | null;
  relatedTargetTemplate?: string | null;
  relatedType?: string | null;
  dimensions?: Record<string, string> | null;
}

export interface MilestonePredicate {
  templateId: string;
  displayName?: string;
  triggerPhase?: string;
  path: string;
  operator: string;
  value?: string;
  values?: string[];
}

export interface DryRunRequest {
  payload?: unknown;
  rawJson?: string;
  forEachPath?: string;
  bindings?: DryRunRuleBinding[];
  redactPaths?: string[];
  milestonePredicates?: MilestonePredicate[];
  adapterDefinition?: Record<string, unknown>;
}

export interface DryRunResponse {
  extractedFields: Record<string, unknown>;
  canonicalEvents: Array<Record<string, unknown>>;
  relatedLinks: Array<Record<string, unknown>>;
  matchedMilestones: Array<Record<string, unknown>>;
  redactedPayload: unknown;
  warnings: string[];
}

export interface PublishResponse {
  publishId: string;
  bundleVersion: number;
  topic: string;
  kafkaOffset: number | null;
  status: string;
  publishedBy: string;
  publishedAt: string;
  familyCount: number;
  adapterCount: number;
  templateCount: number;
  blueprintCount: number;
  summary: Record<string, unknown>;
}

// ---------------------------------------------------------------------------
// Live HTTP/2 SSE DTOs
// ---------------------------------------------------------------------------

export interface UiDeltaEvent {
  eventType: string | null;
  entityKey: string | null;
  customerId: string | null;
  journeyId: string | null;
  orderFamily: string | null;
  orderType: string | null;
  milestoneId: string | null;
  templateId: string | null;
  displayName: string | null;
  status: string | null;
  severity: string | null;
  hasActiveFallout: boolean | null;
  opsAlert: boolean;
  timestamp: string;
  payload: Record<string, unknown>;
}

export interface SseStatsDto {
  activeConnections: number;
  activeChannels: number;
  customerChannels: number;
  entityChannels: number;
  opsAlertSubscribers: number;
  totalEventsPublished: number;
  totalHeartbeatsSent: number;
  totalEmittersPruned: number;
  channelSubscriberCounts: Record<string, number>;
}

// ---------------------------------------------------------------------------
// Authentication & RBAC DTOs (Local Admin today -> Azure AD / Entra ID SSO)
// ---------------------------------------------------------------------------

export interface AuthUser {
  username: string;
  displayName: string;
  email: string;
  /** READ, WRITE, ADMIN: the user's role and every role it implies. */
  roles: string[];
  role?: 'READ' | 'WRITE' | 'ADMIN';
  provider: string;
  expiresAt: string;
}

export interface AuthStatusResponse {
  authEnabled: boolean;
  provider: string;
  azureAdConfigured: boolean;
  /** Local username/password sign-in (local development only). */
  localLoginEnabled?: boolean;
  authenticated: boolean;
  user: AuthUser | null;
  /** What this console build serves (spec 005, FR-041). */
  features?: string[];
}

/** Admin → Users (spec 005, FR-005). */
export interface AdminUsersResponse {
  sso: {
    provider: string;
    tenantId: string | null;
    clientId: string | null;
    redirectPath: string;
    roleMapping: { READ: string; WRITE: string; ADMIN: string };
    noRoleMeans: string;
    sessionHours: number;
  };
  users: Array<{
    subject: string;
    name: string;
    email: string;
    role: 'READ' | 'WRITE' | 'ADMIN';
    appRoles: string[];
    provider: string;
    firstLoginAt: string;
    lastLoginAt: string;
    loginCount: number;
  }>;
}

export interface LoginResponse {
  authenticated: boolean;
  provider: string;
  token: string;
  user: AuthUser;
}

// ---------------------------------------------------------------------------
// Phase 2: Incident Clustering & Microsoft Teams Notifications DTOs
// ---------------------------------------------------------------------------

export interface IncidentDto {
  incidentId: string;
  fingerprint: string;
  domain: string;
  templateId: string;
  errorCode: string;
  orderType: string;
  status: 'OPEN' | 'ACKNOWLEDGED' | 'RESOLVED';
  severity: 'HIGH' | 'CRITICAL';
  title: string;
  current5mCount: number;
  baseline5mAvg: number;
  spikeMultiplier: number;
  impactedEntityCount: number;
  sampleEntityKeys: string[];
  acknowledgedBy: string | null;
  acknowledgedAt: string | null;
  openedAt: string;
  lastSeenAt: string;
  resolvedAt: string | null;
  updatedAt: string;
}

export interface ClusterScanSummary {
  detectedClusters: number;
  newlyOpened: number;
  updatedExisting: number;
  autoResolved: number;
  activeIncidents: IncidentDto[];
}

export interface NotificationChannelDto {
  channelId: string;
  name: string;
  channelType: 'TEAMS_WEBHOOK' | 'GENERIC_WEBHOOK';
  webhookUrl: string;
  config: Record<string, unknown>;
  enabled: boolean;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface AlertRoutingRuleDto {
  ruleId: string;
  name: string;
  priority: number;
  match: Record<string, unknown>;
  channelIds: string[];
  dedupeWindowMinutes: number;
  quietHours: Record<string, unknown>;
  enabled: boolean;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface AlertDeliveryDto {
  deliveryId: string;
  dedupeKey: string;
  ruleId: string | null;
  channelId: string | null;
  entityKey: string | null;
  incidentId: string | null;
  alertKind: 'ORDER_ALERT' | 'INCIDENT_CLUSTER' | 'TEST';
  severity: string | null;
  status:
    | 'SENT'
    | 'DRY_RUN'
    | 'SUPPRESSED_DEDUPE'
    | 'SUPPRESSED_QUIET'
    | 'SUPPRESSED_INCIDENT'
    | 'FAILED';
  httpStatus: number | null;
  errorMessage: string | null;
  payloadPreview: Record<string, unknown>;
  sentAt: string;
}

// ---------------------------------------------------------------------------
// Customer Journey (GET /api/v1/journeys/{entityKey})
// One customer order (anchor) + its line items + companion orders created for it.
// Each member is measured on its own SLA; the journey has its own customer-facing SLA.
// ---------------------------------------------------------------------------
export type JourneyCoupling = 'BLOCKING' | 'PAUSES_PARENT' | 'INDEPENDENT';
export type JourneySlaState = 'ON_TRACK' | 'WARNING' | 'JEOPARDY' | 'BREACHED' | 'MET' | 'MISSED' | 'PAUSED' | 'NO_SLA';

export interface JourneyHold {
  entityKey: string;
  title: string;
  reason: string;
  owningTeam: string | null;
}

export interface JourneyMember {
  entityKey: string;
  role: 'ANCHOR' | 'ITEM' | 'COMPANION' | 'COMPANION_ITEM';
  relationType: string | null;
  coupling: JourneyCoupling | null;
  couplingSource: 'WORKFLOW_CONFIG' | 'LINK' | 'DEFAULT' | null;
  inJourneyScope: boolean;
  holdingJourney: boolean;
  title: string;
  blueprintId: string | null;
  orderType: string | null;
  itemType: string | null;
  status: string;
  jeopardySeverity: string | null;
  currentStep: string | null;
  stepsDone: number;
  stepsTotal: number;
  startedAt: string | null;
  completedAt: string | null;
  ownSla: { state: JourneySlaState; dueAt: string | null; remainingMs: number | null; basis: string };
  owningTeam: string | null;
  visibility: string | null;
  activeFalloutCode: string | null;
  activeFalloutQueue: string | null;
  countsAsCustomerOrder: boolean;
  /** 004/FR-049 */
  health?: Health | null;
}

export interface JourneyResponse {
  journeyId: string;
  anchorOrderId: string;
  customerId: string | null;
  journey: {
    status: string;
    startedAt: string | null;
    dueAt: string | null;
    warningAt: string | null;
    jeopardyAt: string | null;
    completedAt: string | null;
    elapsedMs: number;
    remainingMs: number | null;
    customerPauseMs: number;
    slaState: JourneySlaState;
    heldBy: JourneyHold[];
    criticalPathEntityKey: string | null;
    /** 004/FR-049: worst in-scope member, or the journey SLA clock if worse */
    health?: Health | null;
    /** an in-scope member has an open fallout */
    hasFallout?: boolean;
    summary: string;
  };
  members: JourneyMember[];
  counts: {
    customerOrders: number;
    lineItems: number;
    companions: number;
    blockingCompanions: number;
    independentCompanions: number;
    membersNeedingAttention: number;
  };
}

// ---------------------------------------------------------------------------
// Fallout work queue (GET /api/v1/fallouts)
// ---------------------------------------------------------------------------
export interface FalloutWorkItem {
  falloutId: string;
  entityKey: string;
  entityLevel: string | null;
  orderType: string | null;
  itemType: string | null;
  entityStatus: string | null;
  journeyRole: string | null;
  anchorOrderId: string | null;
  customerId: string | null;
  milestoneId: string | null;
  milestoneName: string | null;
  templateId: string | null;
  errorCode: string | null;
  falloutStatus: string;
  /** Owning team after routing (manual move, then rule, then the event's queue). */
  assignedQueue: string | null;
  assignedQueueName: string | null;
  assignmentSource: FalloutAssignmentSource;
  eventQueue: string | null;
  resolutionAction: string | null;
  source: string | null;
  message: string | null;
  repeat: boolean;
  occurrenceCount: number;
  previousFalloutId: string | null;
  openedAt: string | null;
  resolvedAt: string | null;
  mttrMs: number | null;
  updatedAt: string | null;
  incidentId: string | null;
  incidentTitle: string | null;
  incidentSeverity: string | null;
}

export interface FalloutFacet {
  value: string;
  label: string | null;
  openCount: number;
}

export interface FalloutQueueStats {
  assignedQueue: string;
  displayName: string | null;
  openCount: number;
  oldestOpenAt: string | null;
  resolvedCount: number;
  avgMttrMs: number | null;
  p90MttrMs: number | null;
}

export interface FalloutWorkQueueResponse {
  items: FalloutWorkItem[];
  totalCount: number;
  limit: number;
  offset: number;
  queues: FalloutFacet[];
  errorCodes: FalloutFacet[];
  queueStats: FalloutQueueStats[];
  generatedAt: string;
}

// ---------------------------------------------------------------- fallout routing (V4)

/** How a fallout's owner was decided: moved by hand, frozen history, routing rule, the event's own queue, or none. */
export type FalloutAssignmentSource = 'MANUAL' | 'FROZEN' | 'RULE' | 'EVENT' | 'NONE';

export interface FalloutTeam {
  teamId: string;
  displayName: string;
  description: string | null;
  active: boolean;
  openCount: number;
  ruleCount: number;
  updatedBy: string;
  updatedAt: string | null;
}

export interface FalloutRoutingRule {
  ruleId: number;
  templateId: string;
  milestoneName: string | null;
  errorCode: string | null;
  teamId: string;
  teamName: string;
  openCount: number;
  updatedBy: string;
  updatedAt: string | null;
}

export interface UncoveredMilestone {
  templateId: string;
  milestoneName: string | null;
  openCount: number;
  currentQueues: string[];
}

export interface FalloutRoutingOverview {
  teams: FalloutTeam[];
  rules: FalloutRoutingRule[];
  uncovered: UncoveredMilestone[];
  /** journeySteps: the step names agents see on orders that use this milestone template. */
  milestones: Array<{ templateId: string; milestoneName: string | null; journeySteps: string[] }>;
  knownErrorCodes: string[];
}

export interface FalloutRuleChangeResult {
  rule: FalloutRoutingRule;
  movedOpenFallouts: number;
}

export interface FalloutAssignmentEvent {
  fromTeam: string | null;
  toTeam: string;
  source: 'MANUAL' | 'MANUAL_CLEAR' | 'RULE_CHANGE';
  ruleId: number | null;
  reason: string | null;
  actor: string;
  occurredAt: string;
}

export interface FalloutAssignment {
  falloutId: string;
  teamId: string;
  teamName: string | null;
  source: FalloutAssignmentSource;
  eventQueue: string | null;
  history: FalloutAssignmentEvent[];
}

// ---------------------------------------------------------------------------
// Attention & anomalies (spec 005, batch B2)
// ---------------------------------------------------------------------------

export type AnomalySeverity = 'WARN' | 'HIGH';

export interface AnomalySubject {
  /** ENTITY (an order or item), LANE, DEAD_LETTER, OUTBOX or PIPELINE */
  type: string;
  key: string;
  detail?: string | null;
}

export interface AnomalyDto {
  anomalyId: string;
  ruleId: string;
  kind: string;
  name: string;
  severity: AnomalySeverity | null;
  peakSeverity: AnomalySeverity | null;
  measure: number;
  /** count, minutes, percent (a drop, 005/FR-085) or points (a change in share, 005/FR-086) */
  unit: 'count' | 'minutes' | 'percent' | 'points';
  total: number;
  detail: string;
  status: 'OPEN' | 'ACKNOWLEDGED' | 'RESOLVED';
  acknowledgedBy?: string | null;
  openedAt: string;
  lastSeenAt: string;
  resolvedAt?: string | null;
  pagedAt?: string | null;
  acknowledgedAt?: string | null;
  subjects: AnomalySubject[];
}

/** Orders with their items, for the Overview tiles (005/FR-079). */
export interface OrderItemCount {
  orders: number;
  items: number;
}

export interface OverviewKpis {
  generatedAt: string;
  /** on track + at risk + breached (005/FR-082) */
  inFlight: OrderItemCount;
  onTrack: OrderItemCount;
  atRisk: OrderItemCount;
  breached: OrderItemCount;
  breachedMilestones: number;
  stuck: OrderItemCount;
  notStarted: OrderItemCount;
  completed: OrderItemCount;
  completedOnTime: number;
  /** of the completed orders, share with no milestone past its deadline; null when none completed */
  slaAttainmentPct: number | null;
  inFallout: OrderItemCount;
  rules: Array<{ ruleId: string; name: string; severity: string; total: number }>;
}

/** One group of milestones breached and still open (005/FR-076). */
export interface BreachGroup {
  key: string;
  label: string;
  count: number;
  oldestBreachedAt: string | null;
}

export interface OpenBreachesResponse {
  generatedAt: string;
  total: number;
  byMilestone: BreachGroup[];
  byTeam: BreachGroup[];
  byOrderType: BreachGroup[];
}

export interface AttentionResponse {
  generatedAt: string;
  high: number;
  warn: number;
  anomalies: AnomalyDto[];
}

export interface AnomalyRuleDto {
  ruleId: string;
  kind: string;
  name: string;
  enabled: boolean;
  warnAt: number | null;
  highAt: number | null;
  params: Record<string, number>;
  filter: Record<string, string | number | boolean>;
  builtIn: boolean;
  updatedBy?: string | null;
  updatedAt?: string | null;
}

export interface AnomalyRulesResponse {
  rules: AnomalyRuleDto[];
  kinds: string[];
  filterFields: string[];
}
