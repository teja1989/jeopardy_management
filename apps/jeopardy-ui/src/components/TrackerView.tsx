import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  ArrowLeft,
  ArrowRight,
  BarChart3,
  Check,
  ChevronDown,
  ChevronRight,
  ClipboardCheck,
  Clock,
  Code2,
  Copy,
  Eye,
  EyeOff,
  Flag,
  Layers,
  Link2,
  MapPin,
  MoreHorizontal,
  Package,
  PauseCircle,
  RefreshCw,
  Repeat,
  Search,
  ShieldAlert,
  SlidersHorizontal,
  Sparkles,
  Store,
  Truck,
  User,
  X,
  Zap,
} from 'lucide-react';
import {
  getAnalyticsFacets,
  getCustomerJourneys,
  getCustomerOrders,
  getEntityTimeline,
  getTimelineHistogram,
  listPublicTrackerBlueprints,
  searchTrackerQueue,
  subscribeCustomer,
} from '../api/client';
import type {
  AnalyticsFacetsResponse,
  BlueprintStepDefinition,
  CustomerJourneyResponse,
  CustomerOrdersResponse,
  EntitySummaryDto,
  EntityTimelineResponse,
  FalloutDto,
  JourneyBlueprintRecord,
  JourneyScopeParam,
  MatchedMilestoneDto,
  MilestoneDto,
  MilestoneFacet,
  OrderItemTrackOverviewDto,
  OrderItemTrackSummary,
  SseConnectionState,
  TimelineHistogramResponse,
} from '../api/types';
import {
  formatDurationMs,
  formatElapsedBetween,
  formatShortTime,
  formatTimestamp,
  formatDayTime,
  companionParentOrderId,
} from '../utils/format';
import type { DashboardDrilldownTarget } from './DashboardsView';
import {
  DateRangePicker,
  createPresetRange,
  type TimeRangeValue,
} from './DateRangePicker';
import { entityHealth, worstHealth, HEALTH_META, FALLOUT_BADGE, milestoneHealth, healthLabel, falloutPlacementText } from '../utils/health';
import type { Health } from '../utils/health';
import { RefreshingOverlay } from './RefreshingOverlay';
import { CustomerJourneyPanel } from './journey/CustomerJourneyPanel';
import { WhyPanel } from './journey/WhyPanel';
import { hasFeature } from '../api/features';
import { FalloutFocusCard } from './fallouts/FalloutFocusCard';
import { ScopeToggle, scopeLabel } from './filters/ScopeToggle';
import { ActiveFilterChips, type ActiveFilter } from './filters/ActiveFilterChips';

interface TrackerViewProps {
  initialFilter: DashboardDrilldownTarget | null;
  onClearInitialFilter: () => void;
  onActiveEntityChange?: (entityKey: string | null) => void;
  /** When set, "Back" returns to the screen the user came from (e.g. the fallout work queue). */
  returnTo?: { label: string; onReturn: () => void } | null;
  /** Signed-in admin/operator: may move a fallout to another team from its focus card. */
  canMoveFallouts?: boolean;
}

/** 005/FR-082: the four states (plus All and In flight); Fallout is its own filter, not a state. */
type StatusQuickFilter = 'ALL' | 'OPEN' | 'ON_TRACK' | 'AT_RISK' | 'BREACHED' | 'COMPLETED' | 'FALLOUT';
type MilestoneStatusFilter =
  | 'ANY'
  | 'ACTIVE'
  | 'ATTENTION'
  | 'IN_PROGRESS'
  | 'IN_FALLOUT'
  | 'BREACHED'
  | 'PAUSED'
  | 'COMPLETED';
/** 005/FR-076: orders with a milestone breached and still running, or completed after its deadline. */
type SlaOutcomeFilter = '' | 'BREACHED_OPEN' | 'COMPLETED_LATE';

// "Breached" (a state) already covers breached and still open; this one finds late completions
const SLA_OUTCOME_PILLS: Array<{ id: Exclude<SlaOutcomeFilter, ''>; label: string; title: string }> = [
  { id: 'COMPLETED_LATE', label: 'Completed late', title: 'A milestone completed after its breach deadline' },
];

export function formatLateBy(ms?: number | null): string {
  if (!ms || ms <= 0) return '';
  const min = Math.round(ms / 60_000);
  if (min < 60) return `${Math.max(1, min)}m`;
  const h = Math.floor(min / 60);
  return h < 48 ? `${h}h ${min % 60}m` : `${Math.floor(h / 24)}d ${h % 24}h`;
}

/** "21h" for a deadline 21 hours in the past; '' when not passed. */
export function overdueLabel(deadline: string, now = Date.now()): string {
  const ms = now - new Date(deadline).getTime();
  return ms > 0 ? formatLateBy(ms) : '';
}

type OrderDetailTab = 'progress' | 'linked' | 'account' | 'why' | 'audit';

const MILESTONE_STATE_PILLS: Array<{ id: MilestoneStatusFilter; label: string }> = [
  { id: 'ANY', label: 'Any State' },
  { id: 'ACTIVE', label: 'Active Now' },
  { id: 'ATTENTION', label: 'At Risk / Fallout' },
  { id: 'COMPLETED', label: 'Completed' },
  { id: 'PAUSED', label: 'Paused' },
];

function normalizeMilestoneStatus(raw?: string): MilestoneStatusFilter {
  if (!raw) return 'ANY';
  const upper = raw.trim().toUpperCase();
  if (
    upper === 'ACTIVE' ||
    upper === 'ATTENTION' ||
    upper === 'IN_PROGRESS' ||
    upper === 'IN_FALLOUT' ||
    upper === 'BREACHED' ||
    upper === 'PAUSED' ||
    upper === 'COMPLETED'
  ) {
    return upper;
  }
  return 'ANY';
}

/** 005/FR-082: a matched milestone's pill: its health, with "· Fallout" when it carries an open fallout. */
function matchedMilestoneStatusMeta(m: { status: string; health?: string | null; slaOutcome?: string | null }): {
  label: string;
  pillClass: string;
  dotClass: string;
} {
  const h = milestoneHealth(m);
  const meta = HEALTH_META[h];
  const fallout = (m.status || '').toUpperCase() === 'IN_FALLOUT';
  return {
    label: `${healthLabel(h, m.slaOutcome)}${fallout ? ' · Fallout' : ''}`,
    pillClass: meta.pillClass,
    dotClass: meta.dotClass,
  };
}

interface UnifiedStage {
  stepNumber: number;
  templateId: string;
  title: string;
  status:
    | 'COMPLETED'
    | 'IN_PROGRESS'
    | 'WARNING'
    | 'JEOPARDY'
    | 'IN_FALLOUT'
    | 'BREACHED'
    | 'PAUSED'
    | 'UPCOMING';
  milestone: MilestoneDto | null;
  fallouts: FalloutDto[];
  internalStepId?: string;
}

const FALLOUT_STAGES = [
  { key: 'OPEN', label: 'Issue Detected' },
  { key: 'IN_QUEUE', label: 'Assigned to Ops' },
  { key: 'RETRYING', label: 'Retrying Step' },
  { key: 'RESOLVED', label: 'Resolved' },
] as const;

function prettifyName(raw: string | null | undefined): string {
  if (!raw) return 'Order';
  return raw
    .replace(/^(SALES_|CHANGE_|TMPL_|SUPP_)/, '')
    .replace(/_/g, ' ')
    .toLowerCase()
    .replace(/\b\w/g, (c) => c.toUpperCase());
}

function friendlyEntityTitle(ent: EntitySummaryDto): string {
  if (ent.itemType && ent.itemType !== 'ROOT_ORDER') {
    return prettifyName(ent.itemType);
  }
  if (ent.orderType) {
    return prettifyName(ent.orderType);
  }
  return ent.entityKey;
}

/**
 * 005/FR-082: an order's or item's badge is its health (On track, At risk, Breached, Completed, Not started); an open
 * fallout is a separate red badge beside it, never instead of it.
 */
function humanStatusLabel(status: string, hasActiveFallout?: boolean, health?: string | null): {
  label: string;
  badgeClass: string;
  dotClass: string;
  fallout: boolean;
} {
  const h = entityHealth({ health, status });
  const meta = HEALTH_META[h];
  return {
    label: meta.label,
    badgeClass: meta.pillClass,
    dotClass: meta.dotClass,
    fallout: Boolean(hasActiveFallout) || (status || '').toUpperCase() === 'IN_FALLOUT',
  };
}

/** The red "Fallout" badge beside a health badge. */
const FalloutBadge: React.FC<{ small?: boolean; title?: string }> = ({ small, title }) => (
  <span
    title={title ?? 'An open fallout: someone has to act. The state beside it is its SLA health.'}
    className={`inline-flex items-center rounded-full border font-semibold shrink-0 ${FALLOUT_BADGE.pillClass} ${
      small ? 'px-2 py-0.5 text-[10px]' : 'px-2.5 py-0.5 text-[11px]'
    }`}
  >
    {FALLOUT_BADGE.label}
  </span>
);

function falloutStageIndex(status: string): number {
  const s = (status || '').toUpperCase();
  if (s === 'RESOLVED') return 3;
  if (s === 'RETRYING') return 2;
  if (s === 'IN_QUEUE' || s === 'ASSIGNED' || s === 'ESCALATED') return 1;
  return 0;
}

function classifyMilestonePhase(
  templateId: string,
  displayName: string,
): {
  label: 'Fulfillment' | 'Provisioning' | 'Billing' | 'Order';
  toneClass: string;
} {
  const haystack = `${templateId || ''} ${displayName || ''}`.toUpperCase();
  if (
    /BILL|INVOIC|CHARGE|TAX|CREDIT_APPLY|SETTLE|ACCOUNT_LEDGER|MRC|NRC|AUTOPAY|FINANC|INSTALLMENT|TRADE_IN_CREDIT/.test(
      haystack,
    )
  ) {
    return {
      label: 'Billing',
      toneClass:
        'bg-[#FEF7E0] text-[#B06000] dark:bg-[#332609] dark:text-[#FDD663]',
    };
  }
  if (
    /PROVISION|ACTIVAT|ESIM|SIM_|PORT|LNP|FOC|NETWORK|HLR|HSS|UDM|NUMBER|MSISDN|MDN|IMEI|SWITCH|LINE_SETUP|PLAN_CHANGE|SOC|FEATURE|ROAM|VOICEMAIL|WIFI_CALL|5G|SERVICE_/.test(
      haystack,
    )
  ) {
    return {
      label: 'Provisioning',
      toneClass:
        'bg-[#F3E8FD] text-[#7627BB] dark:bg-[#2D1B3E] dark:text-[#D7AEFB]',
    };
  }
  if (
    /FULFILL|SHIP|DELIVER|PICKUP|BOPIS|STORE|WAREHOUSE|WMS|CARRIER|FEDEX|UPS|USPS|TRACKING|PACK|DISPATCH|INVENTORY|ALLOCAT|LABEL|HANDOFF|KIT|RETURN_SHIP|INSPECT|DEVICE_RESERV/.test(
      haystack,
    )
  ) {
    return {
      label: 'Fulfillment',
      toneClass:
        'bg-[#E6F4EA] text-[#137333] dark:bg-[#132E1C] dark:text-[#81C995]',
    };
  }
  return {
    label: 'Order',
    toneClass:
      'bg-[#E8F0FE] text-[#1967D2] dark:bg-[#004A77]/70 dark:text-[#C2E7FF]',
  };
}

type FulfillmentGroupKey = 'SHIP_TO_HOME' | 'IN_STORE_PICKUP' | 'DIGITAL';

function normalizeFulfillmentGroup(
  fulfillmentType: string | null | undefined,
): FulfillmentGroupKey {
  const ft = (fulfillmentType || '').toUpperCase();
  if (ft === 'SHIP_TO_HOME') return 'SHIP_TO_HOME';
  if (ft === 'IN_STORE_PICKUP') return 'IN_STORE_PICKUP';
  return 'DIGITAL';
}

function inferFulfillmentFromEntity(ent: EntitySummaryDto): {
  fulfillmentType: string;
  fulfillmentLabel: string;
  storeLocation: string | null;
} {
  const attrs = ent.attributes ?? {};
  const rawType = String(
    attrs.fulfillmentType ??
      attrs.fulfillment_type ??
      attrs.fulfillmentMethod ??
      attrs.fulfillment_method ??
      '',
  ).toUpperCase();
  const storeLoc = attrs.storeLocation ?? attrs.store_location ?? attrs.storeId ?? attrs.store_id;
  const storeLocation = storeLoc ? String(storeLoc) : null;
  const itemUpper = (ent.itemType || '').toUpperCase();

  if (
    rawType.includes('PICKUP') ||
    rawType.includes('STORE') ||
    rawType.includes('BOPIS') ||
    Boolean(storeLocation)
  ) {
    return {
      fulfillmentType: 'IN_STORE_PICKUP',
      fulfillmentLabel: 'In-Store Pickup',
      storeLocation,
    };
  }
  if (
    rawType.includes('SHIP') ||
    rawType.includes('DELIVER') ||
    rawType.includes('HOME') ||
    /PHONE|DEVICE|WATCH|TABLET|ACCESSORY|ROUTER|MODEM|HARDWARE|KIT/.test(itemUpper)
  ) {
    return {
      fulfillmentType: 'SHIP_TO_HOME',
      fulfillmentLabel: 'Ship to Home',
      storeLocation: null,
    };
  }
  return {
    fulfillmentType: 'DIGITAL',
    fulfillmentLabel: 'Digital & Service',
    storeLocation: null,
  };
}

function isItemNeedingAttention(status: string, hasActiveFallout: boolean): boolean {
  const s = (status || '').toUpperCase();
  return (
    hasActiveFallout ||
    s === 'IN_FALLOUT' ||
    s === 'BREACHED' ||
    s === 'JEOPARDY' ||
    s === 'WARNING'
  );
}

/**
 * 005/FR-082: a fulfilment track's pill. Its health in the four states; a track whose current step is in fallout says
 * "Fallout" (the track summary does not carry the step's SLA health).
 */
function trackStatusStyle(status: string): {
  shortLabel: string;
  pillClass: string;
  dotClass: string;
  isDone: boolean;
  isIssue: boolean;
} {
  const s = (status || '').toUpperCase();
  if (s === 'IN_FALLOUT' || s === 'FAILED' || s === 'ERROR') {
    return {
      shortLabel: FALLOUT_BADGE.label,
      pillClass: HEALTH_META.BREACHED.pillClass,
      dotClass: HEALTH_META.BREACHED.dotClass,
      isDone: false,
      isIssue: true,
    };
  }
  const h = milestoneHealth({ status: s });
  const meta = HEALTH_META[h];
  return {
    shortLabel: meta.label,
    pillClass: meta.pillClass,
    dotClass: meta.dotClass,
    isDone: h === 'COMPLETED',
    isIssue: h === 'BREACHED' || h === 'AT_RISK',
  };
}

function humanTrackCustomerSummary(track: OrderItemTrackSummary): string {
  const s = (track.status || '').toUpperCase();
  const stepText = track.currentStepName ? track.currentStepName : null;
  const counts =
    track.totalSteps > 0 ? ` (${track.completedSteps}/${track.totalSteps} steps)` : '';
  if (s === 'COMPLETED') {
    return `${track.label}: Completed${stepText ? ` — ${stepText}` : ''}`;
  }
  if (s === 'IN_FALLOUT' || s === 'BREACHED' || s === 'FAILED' || s === 'ERROR') {
    return `${track.label}: Delayed — our team is actively resolving${
      stepText ? ` (${stepText})` : ''
    }`;
  }
  if (s === 'JEOPARDY' || s === 'WARNING' || s === 'DELAYED') {
    return `${track.label}: Running behind schedule${stepText ? ` — ${stepText}` : ''}${counts}`;
  }
  if (s === 'PAUSED' || s === 'ON_HOLD') {
    return `${track.label}: Temporarily on hold${stepText ? ` — ${stepText}` : ''}`;
  }
  if (s === 'IN_PROGRESS' || s === 'ACTIVE') {
    return `${track.label}: In progress${stepText ? ` — ${stepText}` : ''}${counts}`;
  }
  return `${track.label}: Scheduled next`;
}

function mapIncomingStatus(raw?: string): {
  quick: StatusQuickFilter;
  extra?: string;
} {
  if (!raw) return { quick: 'ALL', extra: undefined };
  const st = raw.trim().toUpperCase();
  if (st === 'IN_PROGRESS' || st === 'ACTIVE' || st === 'OPEN') return { quick: 'OPEN', extra: undefined };
  if (st === 'IN_FALLOUT' || st === 'FALLOUT') return { quick: 'FALLOUT', extra: undefined };
  if (st === 'AT_RISK' || st === 'ATTENTION' || st === 'JEOPARDY' || st === 'WARNING') {
    return { quick: 'AT_RISK', extra: undefined };
  }
  if (st === 'ON_TRACK' || st === 'BREACHED' || st === 'COMPLETED') return { quick: st, extra: undefined };
  if (st === 'ALL') return { quick: 'ALL', extra: undefined };
  return { quick: 'ALL', extra: st };
}

export const TrackerView: React.FC<TrackerViewProps> = ({
  initialFilter,
  onClearInitialFilter,
  onActiveEntityChange,
  returnTo,
  canMoveFallouts = false,
}) => {
  const initialStatusMapped = mapIncomingStatus(initialFilter?.status);

  // Mode 1: Search, calendar time range & multi-facet filter state
  const [searchText, setSearchText] = useState('');
  const [timeRange, setTimeRange] = useState<TimeRangeValue>(() =>
    initialFilter?.from && initialFilter?.to
      ? {
          preset: 'custom',
          from: initialFilter.from,
          to: initialFilter.to,
          label: initialFilter.rangeLabel || 'Filtered Range',
        }
      : createPresetRange('all'),
  );
  const [orderTypeFilter, setOrderTypeFilter] = useState<string | undefined>(
    initialFilter?.orderType,
  );
  const [orderFamilyFilter, setOrderFamilyFilter] = useState<string | undefined>(
    initialFilter?.orderFamily,
  );
  const [itemTypeFilter, setItemTypeFilter] = useState<string | undefined>(
    initialFilter?.itemType,
  );
  const [channelFilter, setChannelFilter] = useState<string | undefined>(
    initialFilter?.channel,
  );
  const [regionFilter, setRegionFilter] = useState<string | undefined>(
    initialFilter?.region,
  );
  const [accountTypeFilter, setAccountTypeFilter] = useState<string | undefined>(
    initialFilter?.accountType,
  );
  const [errorCodeFilter, setErrorCodeFilter] = useState<string | undefined>(
    initialFilter?.errorCode,
  );
  const [assignedQueueFilter, setAssignedQueueFilter] = useState<string | undefined>(
    initialFilter?.assignedQueue,
  );
  const [accountIdFilter, setAccountIdFilter] = useState<string | undefined>(
    initialFilter?.customerId && !initialFilter?.entityKey ? initialFilter.customerId : undefined,
  );
  const [dimKeyFilter, setDimKeyFilter] = useState<string | undefined>(initialFilter?.dimKey);
  const [dimValFilter, setDimValFilter] = useState<string | undefined>(initialFilter?.dimVal);
  const [milestoneFilter, setMilestoneFilter] = useState<string | undefined>(
    initialFilter?.milestone,
  );
  const [slaOutcomeFilter, setSlaOutcomeFilter] = useState<SlaOutcomeFilter>(() => {
    const raw = initialFilter?.milestoneStatus?.trim().toUpperCase();
    return raw === 'BREACHED_OPEN' || raw === 'COMPLETED_LATE' ? raw : '';
  });
  const [milestoneStatusFilter, setMilestoneStatusFilter] = useState<MilestoneStatusFilter>(() =>
    normalizeMilestoneStatus(initialFilter?.milestoneStatus),
  );
  const [journeyRoleFilter, setJourneyRoleFilter] = useState<JourneyScopeParam>(
    initialFilter?.journeyRole ?? 'ALL',
  );
  const [milestonePickerOpen, setMilestonePickerOpen] = useState(false);
  const [milestoneQuery, setMilestoneQuery] = useState('');
  const milestonePickerRef = useRef<HTMLDivElement | null>(null);
  const milestoneSearchInputRef = useRef<HTMLInputElement | null>(null);
  const [statusQuickFilter, setStatusQuickFilter] = useState<StatusQuickFilter>(
    initialStatusMapped.quick,
  );
  const [extraStatusFilter, setExtraStatusFilter] = useState<string | undefined>(
    initialStatusMapped.extra,
  );
  const [sortBy, setSortBy] = useState<'attention' | 'newest' | 'oldest'>('attention');
  const [showFiltersDrawer, setShowFiltersDrawer] = useState(false);
  const [showTimelineBar, setShowTimelineBar] = useState(false);
  const [facets, setFacets] = useState<AnalyticsFacetsResponse | null>(null);
  const [histogram, setHistogram] = useState<TimelineHistogramResponse | null>(null);

  // Queue + Blueprints cache
  const [queueItems, setQueueItems] = useState<EntitySummaryDto[]>([]);
  const [queueTotalCount, setQueueTotalCount] = useState(0);
  const [queueQueryMs, setQueueQueryMs] = useState<number | null>(null);
  const [queueLoading, setQueueLoading] = useState(false);
  const [isQueueRefreshing, setIsQueueRefreshing] = useState(false);
  const queueReqSeqRef = useRef(0);
  const queueForegroundInFlightRef = useRef(false);
  const [expandedOrders, setExpandedOrders] = useState<Record<string, boolean>>({});
  const [blueprintsById, setBlueprintsById] = useState<Map<string, JourneyBlueprintRecord>>(
    new Map(),
  );

  // Selected entity (null => Mode 1 Full-Width Directory; non-null => Mode 2 Order Detail Page)
  const [selectedEntityKey, setSelectedEntityKey] = useState<string | null>(
    initialFilter?.entityKey || null,
  );
  const [selectedCustomerId, setSelectedCustomerId] = useState<string>(
    initialFilter?.customerId || '',
  );

  // Mode 2: Tabbed Order Detail state
  const [detailTab, setDetailTab] = useState<OrderDetailTab>('progress');
  // Fallout-first drill-down: when the user came from a fallout, pin it at the top of the order page.
  const [focusFalloutId, setFocusFalloutId] = useState<string | null>(initialFilter?.falloutId ?? null);
  const [journeyData, setJourneyData] = useState<CustomerJourneyResponse | null>(null);
  const [customerOrders, setCustomerOrders] = useState<CustomerOrdersResponse | null>(null);
  const [accountOrdersFilter, setAccountOrdersFilter] = useState<
    'ALL' | 'ACTIVE' | 'ATTENTION' | 'COMPLETED'
  >('ALL');
  const [linkedAudience, setLinkedAudience] = useState<'ALL' | 'CUSTOMER' | 'INTERNAL'>('ALL');
  const [timelineData, setTimelineData] = useState<EntityTimelineResponse | null>(null);
  const [timelineLoading, setTimelineLoading] = useState(false);
  const [timelineError, setTimelineError] = useState<string | null>(null);
  const [selectedStageIndex, setSelectedStageIndex] = useState<number | null>(null);
  const [stagePhaseFilter, setStagePhaseFilter] = useState<
    'ALL' | 'Fulfillment' | 'Provisioning' | 'Billing' | 'Order'
  >('ALL');

  // Technical Audit tab state (only fetches ClickHouse when detailTab === 'audit')
  const [includeNoise, setIncludeNoise] = useState(false);
  const [expandedEventId, setExpandedEventId] = useState<string | null>(null);

  // Overflow menu & copy feedback
  const [overflowMenuOpen, setOverflowMenuOpen] = useState(false);
  const overflowMenuRef = useRef<HTMLDivElement | null>(null);
  const [copiedAction, setCopiedAction] = useState<
    'id' | 'summary' | 'api' | 'customerUpdate' | null
  >(null);

  // Live SSE state & refs
  const [sseState, setSseState] = useState<SseConnectionState>('CLOSED');
  const reloadDebounceRef = useRef<number | null>(null);
  const selectedEntityKeyRef = useRef<string | null>(selectedEntityKey);
  const detailTabRef = useRef<OrderDetailTab>(detailTab);
  const includeNoiseRef = useRef<boolean>(includeNoise);
  const rawAuditLoadedKeyRef = useRef<string | null>(null);
  const timelineReqSeqRef = useRef<number>(0);
  const isInDetailView = Boolean(selectedEntityKey);

  useEffect(() => {
    selectedEntityKeyRef.current = selectedEntityKey;
    onActiveEntityChange?.(selectedEntityKey);
  }, [selectedEntityKey, onActiveEntityChange]);

  useEffect(() => {
    detailTabRef.current = detailTab;
    includeNoiseRef.current = includeNoise;
  }, [detailTab, includeNoise]);

  // Close overflow menu on outside click
  useEffect(() => {
    if (!overflowMenuOpen) return;
    const handleClickOutside = (e: MouseEvent) => {
      if (overflowMenuRef.current && !overflowMenuRef.current.contains(e.target as Node)) {
        setOverflowMenuOpen(false);
      }
    };
    document.addEventListener('mousedown', handleClickOutside);
    return () => document.removeEventListener('mousedown', handleClickOutside);
  }, [overflowMenuOpen]);

  // Close Milestone Picker popover on outside click / Escape and autofocus search input
  useEffect(() => {
    if (!milestonePickerOpen) return;
    const focusTimer = window.setTimeout(() => {
      milestoneSearchInputRef.current?.focus();
    }, 10);
    const handleClickOutside = (e: MouseEvent) => {
      if (milestonePickerRef.current && !milestonePickerRef.current.contains(e.target as Node)) {
        setMilestonePickerOpen(false);
      }
    };
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setMilestonePickerOpen(false);
      }
    };
    document.addEventListener('mousedown', handleClickOutside);
    document.addEventListener('keydown', handleKeyDown);
    return () => {
      window.clearTimeout(focusTimer);
      document.removeEventListener('mousedown', handleClickOutside);
      document.removeEventListener('keydown', handleKeyDown);
    };
  }, [milestonePickerOpen]);

  // Load active blueprints from public read-only tracker endpoint
  useEffect(() => {
    void listPublicTrackerBlueprints()
      .then((bps) => {
        setBlueprintsById(new Map(bps.map((b) => [b.blueprintId, b])));
      })
      .catch(() => {
        // Non-fatal; tracker falls back to recorded milestones
      });
  }, []);

  // Load live facet values once (30s server-cached) for data-driven Filters Drawer
  useEffect(() => {
    void getAnalyticsFacets()
      .then((res) => setFacets(res))
      .catch(() => {
        // Non-fatal
      });
  }, []);

  // Sync incoming drill-down targets from Overview / Fallouts / Command Palette / AI Assistant
  useEffect(() => {
    if (!initialFilter) return;

    if (initialFilter.entityKey) {
      setFocusFalloutId(initialFilter.falloutId ?? null);
      setSelectedEntityKey(initialFilter.entityKey);
      setDetailTab('progress');
      setSelectedStageIndex(null);
      if (initialFilter.customerId) {
        setSelectedCustomerId(initialFilter.customerId);
      }
      return;
    }

    // Filter-only drilldown -> open Mode 1 Full-Width Orders List pre-filtered
    setSelectedEntityKey(null);
    setOrderFamilyFilter(initialFilter.orderFamily);
    setOrderTypeFilter(initialFilter.orderType);
    setItemTypeFilter(initialFilter.itemType);
    setChannelFilter(initialFilter.channel);
    setRegionFilter(initialFilter.region);
    setAccountTypeFilter(initialFilter.accountType);
    setErrorCodeFilter(initialFilter.errorCode);
    setAssignedQueueFilter(initialFilter.assignedQueue);
    setAccountIdFilter(initialFilter.customerId);
    setDimKeyFilter(initialFilter.dimKey);
    setDimValFilter(initialFilter.dimVal);
    setMilestoneFilter(initialFilter.milestone);
    setMilestoneStatusFilter(normalizeMilestoneStatus(initialFilter.milestoneStatus));
    {
      const raw = initialFilter.milestoneStatus?.trim().toUpperCase();
      setSlaOutcomeFilter(raw === 'BREACHED_OPEN' || raw === 'COMPLETED_LATE' ? raw : '');
    }
    setJourneyRoleFilter(initialFilter.journeyRole ?? 'ALL');
    const mapped = mapIncomingStatus(initialFilter.status);
    setStatusQuickFilter(mapped.quick);
    setExtraStatusFilter(mapped.extra);
    if (initialFilter.from && initialFilter.to) {
      setTimeRange({
        preset: 'custom',
        from: initialFilter.from,
        to: initialFilter.to,
        label: initialFilter.rangeLabel || 'Filtered Range',
      });
    } else {
      setTimeRange(createPresetRange('all'));
    }
  }, [initialFilter]);

  const loadQueue = useCallback(
    async (options?: { background?: boolean }) => {
      const isBg = Boolean(options?.background);
      if (isBg && queueForegroundInFlightRef.current) {
        return;
      }
      const reqSeq = ++queueReqSeqRef.current;
      if (!isBg) {
        queueForegroundInFlightRef.current = true;
        setQueueLoading(true);
        setIsQueueRefreshing(true);
      }
      try {
        const apiStatus =
          statusQuickFilter === 'ALL'
            ? extraStatusFilter
            : statusQuickFilter === 'FALLOUT'
              ? undefined
              : statusQuickFilter;

        const res = await searchTrackerQueue({
          q: searchText || undefined,
          orderFamily: orderFamilyFilter,
          orderType: orderTypeFilter,
          itemType: itemTypeFilter,
          channel: channelFilter,
          region: regionFilter,
          accountType: accountTypeFilter,
          errorCode: errorCodeFilter,
          assignedQueue: assignedQueueFilter,
          customerId: accountIdFilter,
          milestone: milestoneFilter,
          // an SLA outcome works without choosing a milestone; a chosen milestone narrows it
          milestoneStatus: slaOutcomeFilter
            ? slaOutcomeFilter
            : milestoneFilter && milestoneStatusFilter !== 'ANY'
              ? milestoneStatusFilter
              : undefined,
          journeyRole: journeyRoleFilter !== 'ALL' ? journeyRoleFilter : undefined,
          dimKey: dimKeyFilter,
          dimVal: dimValFilter,
          from: timeRange.from,
          to: timeRange.to,
          sortBy,
          hasActiveFallout: statusQuickFilter === 'FALLOUT' ? true : undefined,
          status: apiStatus,
          limit: 80,
        });

        if (reqSeq !== queueReqSeqRef.current) {
          return;
        }

        const seen = new Set<string>();
        const unique = res.items.filter((it) => {
          if (seen.has(it.entityKey)) return false;
          seen.add(it.entityKey);
          return true;
        });
        setQueueItems(unique);
        setQueueTotalCount(res.totalCount);
        setQueueQueryMs(typeof res.queryMs === 'number' ? res.queryMs : null);
      } catch {
        // handled silently
      } finally {
        if (reqSeq === queueReqSeqRef.current && !isBg) {
          queueForegroundInFlightRef.current = false;
          setQueueLoading(false);
          setIsQueueRefreshing(false);
        }
      }
    },
    [
      searchText,
      orderFamilyFilter,
      orderTypeFilter,
      itemTypeFilter,
      channelFilter,
      regionFilter,
      accountTypeFilter,
      errorCodeFilter,
      assignedQueueFilter,
      accountIdFilter,
      milestoneFilter,
      milestoneStatusFilter,
      slaOutcomeFilter,
      journeyRoleFilter,
      dimKeyFilter,
      dimValFilter,
      timeRange.from,
      timeRange.to,
      sortBy,
      statusQuickFilter,
      extraStatusFilter,
    ],
  );

  // Fetch queue only when in Mode 1 (Full-Width Orders List)
  useEffect(() => {
    if (selectedEntityKey !== null) {
      queueReqSeqRef.current += 1;
      queueForegroundInFlightRef.current = false;
      setQueueLoading(false);
      setIsQueueRefreshing(false);
      return;
    }
    const id = window.setTimeout(() => void loadQueue(), 160);
    return () => window.clearTimeout(id);
  }, [loadQueue, selectedEntityKey]);

  // Quiet background refresh every 15s while viewing Orders directory
  useEffect(() => {
    if (selectedEntityKey !== null) return;
    const id = window.setInterval(() => {
      void loadQueue({ background: true });
    }, 15000);
    return () => window.clearInterval(id);
  }, [loadQueue, selectedEntityKey]);

  // Optional Order Volume Timeline histogram (only when Timeline toggle is ON in Mode 1)
  useEffect(() => {
    if (selectedEntityKey !== null || !showTimelineBar) return;
    let cancelled = false;
    void getTimelineHistogram({
      journeyRole: journeyRoleFilter !== 'ALL' ? journeyRoleFilter : undefined,
      orderFamily: orderFamilyFilter,
      orderType: orderTypeFilter,
      itemType: itemTypeFilter,
      accountType: accountTypeFilter,
      channel: channelFilter,
      region: regionFilter,
      from: timeRange.from,
      to: timeRange.to,
    })
      .then((res) => {
        if (!cancelled) setHistogram(res);
      })
      .catch(() => {
        if (!cancelled) setHistogram(null);
      });
    return () => {
      cancelled = true;
    };
  }, [
    selectedEntityKey,
    showTimelineBar,
    journeyRoleFilter,
    orderFamilyFilter,
    orderTypeFilter,
    itemTypeFilter,
    accountTypeFilter,
    channelFilter,
    regionFilter,
    timeRange.from,
    timeRange.to,
  ]);

  const loadCustomerJourneys = useCallback(async (cid: string) => {
    if (!cid) {
      setJourneyData(null);
      setCustomerOrders(null);
      return;
    }
    try {
      const [jRes, oRes] = await Promise.all([
        getCustomerJourneys(cid).catch(() => null),
        getCustomerOrders(cid).catch(() => null),
      ]);
      setJourneyData(jRes);
      setCustomerOrders(oRes);
    } catch {
      setJourneyData(null);
      setCustomerOrders(null);
    }
  }, []);

  // Fast path: rawLimit=0 skips ClickHouse (<10ms pure PG) until user opens Technical Audit tab!
  const loadTimeline = useCallback(async (key: string, loadRawAudit: boolean, noise: boolean) => {
    if (!key) return;
    const reqSeq = ++timelineReqSeqRef.current;
    setTimelineLoading(true);
    setTimelineError(null);
    try {
      const res = await getEntityTimeline(key, noise, loadRawAudit ? 100 : 0);
      if (reqSeq !== timelineReqSeqRef.current) return;
      setTimelineData(res);
      rawAuditLoadedKeyRef.current = loadRawAudit ? `${key}|${noise}` : null;
      // Keep selectedCustomerId strictly synced with the currently tracked Order's account
      if (res.entity?.customerId) {
        setSelectedCustomerId(res.entity.customerId);
      } else {
        setSelectedCustomerId('');
      }
    } catch (err) {
      if (reqSeq !== timelineReqSeqRef.current) return;
      setTimelineError(err instanceof Error ? err.message : 'Failed to load order timeline');
    } finally {
      if (reqSeq === timelineReqSeqRef.current) {
        setTimelineLoading(false);
      }
    }
  }, []);

  // Bug 1 Fix: Fetch fast PG-only timeline (rawLimit=0) ONLY when selectedEntityKey changes
  useEffect(() => {
    setStagePhaseFilter('ALL');
    if (!selectedEntityKey) {
      rawAuditLoadedKeyRef.current = null;
      return;
    }
    rawAuditLoadedKeyRef.current = null;
    if (detailTabRef.current !== 'audit') {
      void loadTimeline(selectedEntityKey, false, includeNoiseRef.current);
    }
  }, [selectedEntityKey, loadTimeline]);

  // Bug 1 Fix: Fetch raw ClickHouse audit events ONLY when Audit tab is opened (or noise toggled) and not yet cached
  useEffect(() => {
    if (!selectedEntityKey || detailTab !== 'audit') return;
    const auditCacheKey = `${selectedEntityKey}|${includeNoise}`;
    if (rawAuditLoadedKeyRef.current === auditCacheKey) return;
    void loadTimeline(selectedEntityKey, true, includeNoise);
  }, [selectedEntityKey, detailTab, includeNoise, loadTimeline]);

  // Bug 2 Fix: Keep Customer Journeys/Orders warm while switching sibling items of the SAME order
  useEffect(() => {
    if (!isInDetailView || !selectedCustomerId) return;
    void loadCustomerJourneys(selectedCustomerId);
  }, [isInDetailView, selectedCustomerId, loadCustomerJourneys]);

  // Bug 2 Fix: Keep Live SSE connected while switching sibling items of the SAME order
  useEffect(() => {
    if (!isInDetailView || !selectedCustomerId) {
      setSseState('CLOSED');
      return undefined;
    }
    const sub = subscribeCustomer(
      selectedCustomerId,
      () => {
        if (reloadDebounceRef.current) window.clearTimeout(reloadDebounceRef.current);
        reloadDebounceRef.current = window.setTimeout(() => {
          void loadCustomerJourneys(selectedCustomerId);
          if (selectedEntityKeyRef.current) {
            void loadTimeline(
              selectedEntityKeyRef.current,
              detailTabRef.current === 'audit',
              includeNoiseRef.current,
            );
          }
        }, 400);
      },
      (state) => setSseState(state),
    );
    return () => {
      sub.close();
      if (reloadDebounceRef.current) window.clearTimeout(reloadDebounceRef.current);
    };
  }, [isInDetailView, selectedCustomerId, loadCustomerJourneys, loadTimeline]);

  // Navigation helpers
  const openOrder = useCallback((entityKey: string, customerId?: string | null) => {
    setFocusFalloutId(null);
    setSelectedEntityKey(entityKey);
    setDetailTab('progress');
    setSelectedStageIndex(null);
    setExpandedEventId(null);
    setOverflowMenuOpen(false);
    if (customerId) {
      setSelectedCustomerId(customerId);
    }
  }, []);

  const backToOrders = useCallback(() => {
    setFocusFalloutId(null);
    setSelectedEntityKey(null);
    setTimelineData(null);
    setTimelineError(null);
    setSelectedStageIndex(null);
    setDetailTab('progress');
    setOverflowMenuOpen(false);
    rawAuditLoadedKeyRef.current = null;
    if (initialFilter?.entityKey) {
      onClearInitialFilter();
    }
  }, [initialFilter?.entityKey, onClearInitialFilter]);

  const resetAllFilters = useCallback(() => {
    setOrderFamilyFilter(undefined);
    setOrderTypeFilter(undefined);
    setItemTypeFilter(undefined);
    setChannelFilter(undefined);
    setRegionFilter(undefined);
    setAccountTypeFilter(undefined);
    setErrorCodeFilter(undefined);
    setAssignedQueueFilter(undefined);
    setAccountIdFilter(undefined);
    setMilestoneFilter(undefined);
    setMilestoneStatusFilter('ANY');
    setSlaOutcomeFilter('');
    setJourneyRoleFilter('ALL');
    setMilestoneQuery('');
    setMilestonePickerOpen(false);
    setDimKeyFilter(undefined);
    setDimValFilter(undefined);
    setExtraStatusFilter(undefined);
    setStatusQuickFilter('ALL');
    setSortBy('attention');
    onClearInitialFilter();
  }, [onClearInitialFilter]);

  const copyWithFeedback = useCallback(
    (kind: 'id' | 'summary' | 'api' | 'customerUpdate', text: string) => {
      if (navigator.clipboard) {
        void navigator.clipboard.writeText(text);
      }
      setCopiedAction(kind);
      window.setTimeout(() => {
        setCopiedAction((cur) => (cur === kind ? null : cur));
      }, 1800);
    },
    [],
  );

  // Group queue items by root Order # for Mode 1 table
  const groupedOrders = useMemo(() => {
    const groups = new Map<
      string,
      {
        orderId: string;
        root: EntitySummaryDto | null;
        children: EntitySummaryDto[];
        customerId: string | null;
        worstHealth: Health;
        hasFallout: boolean;
      }
    >();

    for (const item of queueItems) {
      const rootId = item.entityKey.includes(':')
        ? item.entityKey.split(':')[0]
        : item.entityKey;
      let grp = groups.get(rootId);
      if (!grp) {
        grp = {
          orderId: rootId,
          root: null,
          children: [],
          customerId: item.customerId,
          worstHealth: entityHealth(item),
          hasFallout: false,
        };
        groups.set(rootId, grp);
      }
      if (!item.entityKey.includes(':')) {
        grp.root = item;
      } else {
        grp.children.push(item);
      }
      if (!grp.customerId && item.customerId) {
        grp.customerId = item.customerId;
      }
      // the order's health is its worst record; a fallout on any record shows as its own badge
      grp.worstHealth = worstHealth([grp.worstHealth, entityHealth(item)]);
      grp.hasFallout = grp.hasFallout || item.hasActiveFallout || item.status === 'IN_FALLOUT';
    }

    return Array.from(groups.values());
  }, [queueItems]);

  // Sorted live milestones for the Milestone Picker popover
  const sortedMilestoneFacets = useMemo<MilestoneFacet[]>(() => {
    const raw = facets?.milestones ?? [];
    return [...raw].sort((a, b) => {
      if (b.activeCount !== a.activeCount) return b.activeCount - a.activeCount;
      if (b.totalCount !== a.totalCount) return b.totalCount - a.totalCount;
      return (a.displayName || a.templateId).localeCompare(b.displayName || b.templateId);
    });
  }, [facets?.milestones]);

  const filteredMilestoneFacets = useMemo<MilestoneFacet[]>(() => {
    const q = milestoneQuery.trim().toLowerCase();
    if (!q) return sortedMilestoneFacets;
    return sortedMilestoneFacets.filter(
      (m) =>
        (m.displayName || '').toLowerCase().includes(q) ||
        (m.templateId || '').toLowerCase().includes(q) ||
        (m.domain || '').toLowerCase().includes(q),
    );
  }, [sortedMilestoneFacets, milestoneQuery]);

  const selectedMilestoneDisplayName = useMemo(() => {
    if (!milestoneFilter) return null;
    const match = sortedMilestoneFacets.find(
      (m) =>
        m.templateId.toLowerCase() === milestoneFilter.toLowerCase() ||
        m.displayName.toLowerCase() === milestoneFilter.toLowerCase(),
    );
    return match ? match.displayName || prettifyName(match.templateId) : prettifyName(milestoneFilter);
  }, [milestoneFilter, sortedMilestoneFacets]);

  // Active drawer/drilldown filter count for Filters button badge
  const activeFilterCount = useMemo(() => {
    let count = 0;
    if (orderTypeFilter) count++;
    if (orderFamilyFilter) count++;
    if (itemTypeFilter) count++;
    if (channelFilter) count++;
    if (regionFilter) count++;
    if (accountTypeFilter) count++;
    if (errorCodeFilter) count++;
    if (assignedQueueFilter) count++;
    if (accountIdFilter) count++;
    if (milestoneFilter) count++;
    if (milestoneFilter && milestoneStatusFilter !== 'ANY' && !slaOutcomeFilter) count++;
    if (slaOutcomeFilter) count++;
    if (journeyRoleFilter !== 'ALL') count++;
    if (dimKeyFilter && dimValFilter) count++;
    if (extraStatusFilter) count++;
    // Sort order is not a filter: it never hides orders, so it is not counted (or shown as a chip).
    return count;
  }, [
    orderTypeFilter,
    orderFamilyFilter,
    itemTypeFilter,
    channelFilter,
    regionFilter,
    accountTypeFilter,
    errorCodeFilter,
    assignedQueueFilter,
    accountIdFilter,
    milestoneFilter,
    milestoneStatusFilter,
    slaOutcomeFilter,
    journeyRoleFilter,
    dimKeyFilter,
    dimValFilter,
    extraStatusFilter,
    sortBy,
  ]);

  // Active drilldown chips
  const activeFilterChips = useMemo(() => {
    const chips: Array<{ id: string; label: string; onClear: () => void }> = [];
    if (accountIdFilter) {
      chips.push({
        id: 'account',
        label: `Account: ${accountIdFilter}`,
        onClear: () => setAccountIdFilter(undefined),
      });
    }
    if (errorCodeFilter) {
      chips.push({
        id: 'error',
        label: `Error: ${errorCodeFilter}`,
        onClear: () => setErrorCodeFilter(undefined),
      });
    }
    if (assignedQueueFilter) {
      chips.push({
        id: 'queue',
        label: `Queue: ${assignedQueueFilter}`,
        onClear: () => setAssignedQueueFilter(undefined),
      });
    }
    if (orderTypeFilter) {
      chips.push({
        id: 'orderType',
        label: `Order Type: ${orderTypeFilter}`,
        onClear: () => setOrderTypeFilter(undefined),
      });
    }
    if (orderFamilyFilter) {
      chips.push({
        id: 'orderFamily',
        label: `Family: ${orderFamilyFilter}`,
        onClear: () => setOrderFamilyFilter(undefined),
      });
    }
    if (itemTypeFilter) {
      chips.push({
        id: 'itemType',
        label: `Item: ${prettifyName(itemTypeFilter)}`,
        onClear: () => setItemTypeFilter(undefined),
      });
    }
    if (channelFilter) {
      chips.push({
        id: 'channel',
        label: `Channel: ${channelFilter}`,
        onClear: () => setChannelFilter(undefined),
      });
    }
    if (regionFilter) {
      chips.push({
        id: 'region',
        label: `Region: ${regionFilter}`,
        onClear: () => setRegionFilter(undefined),
      });
    }
    if (accountTypeFilter) {
      chips.push({
        id: 'accountType',
        label: `Tier: ${accountTypeFilter}`,
        onClear: () => setAccountTypeFilter(undefined),
      });
    }
    if (extraStatusFilter) {
      chips.push({
        id: 'extraStatus',
        label: `Status: ${extraStatusFilter}`,
        onClear: () => setExtraStatusFilter(undefined),
      });
    }
    if (dimKeyFilter && dimValFilter) {
      chips.push({
        id: 'dim',
        label: `${dimKeyFilter}=${dimValFilter}`,
        onClear: () => {
          setDimKeyFilter(undefined);
          setDimValFilter(undefined);
        },
      });
    }
    return chips;
  }, [
    accountIdFilter,
    errorCodeFilter,
    assignedQueueFilter,
    orderTypeFilter,
    orderFamilyFilter,
    itemTypeFilter,
    channelFilter,
    regionFilter,
    accountTypeFilter,
    extraStatusFilter,
    dimKeyFilter,
    dimValFilter,
  ]);

  const customerEntities = useMemo(() => {
    const seen = new Set<string>();
    const all: EntitySummaryDto[] = [];
    for (const grp of journeyData?.journeys ?? []) {
      for (const e of grp.entities) {
        if (!seen.has(e.entityKey)) {
          seen.add(e.entityKey);
          all.push(e);
        }
      }
    }
    return all;
  }, [journeyData]);

  // Bug 3 Fix: Instant Optimistic Entity & same-order continuity while milestones sync
  const isTimelineSynced = Boolean(
    selectedEntityKey && timelineData?.entity?.entityKey === selectedEntityKey,
  );
  const syncedTimeline = isTimelineSynced ? timelineData : null;

  const sameOrderTimeline = useMemo<EntityTimelineResponse | null>(() => {
    if (!selectedEntityKey || !timelineData?.entity?.entityKey) return null;
    const selRoot = selectedEntityKey.includes(':')
      ? selectedEntityKey.split(':')[0]
      : selectedEntityKey;
    const dataRoot = timelineData.entity.entityKey.includes(':')
      ? timelineData.entity.entityKey.split(':')[0]
      : timelineData.entity.entityKey;
    return selRoot === dataRoot ? timelineData : null;
  }, [selectedEntityKey, timelineData]);

  const optimisticEntity = useMemo<EntitySummaryDto | null>(() => {
    if (!selectedEntityKey) return null;
    if (syncedTimeline?.entity) return syncedTimeline.entity;
    const fromOrder = sameOrderTimeline?.orderEntities?.find(
      (e) => e.entityKey === selectedEntityKey,
    );
    if (fromOrder) return fromOrder;
    const fromQueue = queueItems.find((e) => e.entityKey === selectedEntityKey);
    if (fromQueue) return fromQueue;
    const fromCustomer = customerEntities.find((e) => e.entityKey === selectedEntityKey);
    if (fromCustomer) return fromCustomer;
    const fromOverview = sameOrderTimeline?.itemOverviews?.find(
      (o) => o.entityKey === selectedEntityKey,
    );
    if (fromOverview) {
      return {
        entityKey: fromOverview.entityKey,
        createdAt: null,
        entityLevel: fromOverview.entityLevel,
        orderFamily: null,
        orderType: fromOverview.orderType,
        itemType: fromOverview.itemType,
        parentEntityKey: selectedEntityKey.includes(':')
          ? selectedEntityKey.split(':')[0]
          : null,
        customerId: selectedCustomerId || sameOrderTimeline?.entity?.customerId || null,
        subscriberId: null,
        accountType: sameOrderTimeline?.entity?.accountType ?? null,
        channel: sameOrderTimeline?.entity?.channel ?? null,
        region: sameOrderTimeline?.entity?.region ?? null,
        journeyId: sameOrderTimeline?.entity?.journeyId ?? null,
        blueprintId: null,
        blueprintVersion: null,
        status: fromOverview.status,
        jeopardySeverity: null,
        hasActiveFallout: fromOverview.hasActiveFallout,
        predictedP50At: fromOverview.predictedP50At,
        predictedP90At: null,
        breachProbability: null,
        attributes: null,
        lastEventTime: null,
        updatedAt: null,
        closedAt: fromOverview.closedAt,
      };
    }
    return null;
  }, [
    selectedEntityKey,
    syncedTimeline,
    sameOrderTimeline,
    queueItems,
    customerEntities,
    selectedCustomerId,
  ]);

  const entity = optimisticEntity;
  // 005/FR-082: an order's page shows the order's health (its worst record, as the Overview counts it) and a Fallout
  // badge when the order or any of its items has an open fallout
  const heroItems = entity && (entity.entityLevel || '').toUpperCase() !== 'ORDER_ITEM'
    ? (sameOrderTimeline?.itemOverviews ?? []).filter((o) => (o.entityLevel || '').toUpperCase() === 'ORDER_ITEM')
    : [];
  const heroFalloutItems = heroItems.filter((o) => o.hasActiveFallout || (o.status || '').toUpperCase() === 'IN_FALLOUT').length;
  const heroStatus = entity
    ? humanStatusLabel(
        entity.status,
        entity.hasActiveFallout || heroFalloutItems > 0,
        heroItems.length > 0 && entity.status !== 'COMPLETED' && entity.status !== 'CANCELLED'
          ? worstHealth([entityHealth(entity), ...heroItems.map((o) => entityHealth(o))])
          : entity.health,
      )
    : null;

  // Mode 2: Deduplicated step-by-step milestone stage list (strictly from syncedTimeline)
  const stages = useMemo<UnifiedStage[]>(() => {
    if (!syncedTimeline) return [];

    const latestByTemplate = new Map<string, MilestoneDto>();
    for (const m of syncedTimeline.milestones) {
      const prev = latestByTemplate.get(m.templateId);
      if (!prev) {
        latestByTemplate.set(m.templateId, m);
      } else {
        const prevTs = new Date(prev.updatedAt || prev.createdAt || 0).getTime();
        const currTs = new Date(m.updatedAt || m.createdAt || 0).getTime();
        if (currTs >= prevTs) {
          latestByTemplate.set(m.templateId, m);
        }
      }
    }

    const falloutsFor = (templateId: string, milestoneId?: string): FalloutDto[] =>
      (syncedTimeline.fallouts ?? []).filter(
        (f) =>
          (f.templateId && f.templateId === templateId) ||
          (milestoneId && f.milestoneId === milestoneId),
      );

    const bp = syncedTimeline.entity.blueprintId
      ? blueprintsById.get(syncedTimeline.entity.blueprintId)
      : undefined;
    const bpSteps = Array.isArray((bp?.definition as Record<string, unknown> | undefined)?.steps)
      ? (((bp?.definition as Record<string, unknown>).steps as BlueprintStepDefinition[]) ?? [])
      : [];

    if (bpSteps.length > 0) {
      const list: UnifiedStage[] = bpSteps.map((step, idx) => {
        const tid = step.useTemplate || String((step as Record<string, unknown>).templateId || '');
        const rec = latestByTemplate.get(tid) ?? null;
        const flts = falloutsFor(tid, rec?.milestoneId ?? step.stepId);
        const hasOpenFallout = flts.some((f) => f.falloutStatus !== 'RESOLVED');

        let status: UnifiedStage['status'] = 'UPCOMING';
        if (hasOpenFallout) {
          status = 'IN_FALLOUT';
        } else if (rec) {
          const st = rec.status.toUpperCase();
          if (st === 'COMPLETED') status = 'COMPLETED';
          else if (st === 'BREACHED') status = 'BREACHED';
          else if (st === 'JEOPARDY') status = 'JEOPARDY';
          else if (st === 'WARNING') status = 'WARNING';
          else if (st === 'PAUSED') status = 'PAUSED';
          else if (st === 'IN_FALLOUT') status = 'IN_FALLOUT';
          else status = 'IN_PROGRESS';
        } else if (syncedTimeline.entity.status === 'COMPLETED') {
          status = 'COMPLETED';
        }

        return {
          stepNumber: idx + 1,
          templateId: tid,
          title: rec?.displayName || step.displayName || prettifyName(tid),
          status,
          milestone: rec,
          fallouts: flts,
          internalStepId: rec?.milestoneId || step.stepId,
        };
      });

      const hasActive = list.some(
        (s) =>
          s.status === 'IN_PROGRESS' ||
          s.status === 'IN_FALLOUT' ||
          s.status === 'JEOPARDY' ||
          s.status === 'WARNING' ||
          s.status === 'BREACHED' ||
          s.status === 'PAUSED',
      );
      if (!hasActive && syncedTimeline.entity.status !== 'COMPLETED') {
        const firstUpcoming = list.findIndex((s) => s.status === 'UPCOMING');
        if (firstUpcoming >= 0) {
          list[firstUpcoming] = { ...list[firstUpcoming], status: 'IN_PROGRESS' };
        }
      }
      return list;
    }

    return Array.from(latestByTemplate.values())
      .sort((a, b) => a.sequenceNo - b.sequenceNo)
      .map((m, idx) => {
        const flts = falloutsFor(m.templateId, m.milestoneId);
        const hasOpenFallout = flts.some((f) => f.falloutStatus !== 'RESOLVED');
        const st = hasOpenFallout ? 'IN_FALLOUT' : (m.status.toUpperCase() as UnifiedStage['status']);
        return {
          stepNumber: idx + 1,
          templateId: m.templateId,
          title: m.displayName || prettifyName(m.templateId),
          status: st,
          milestone: m,
          fallouts: flts,
          internalStepId: m.milestoneId,
        };
      });
  }, [syncedTimeline, blueprintsById]);

  const firstOpenStageIndex = useMemo(() => stages.findIndex((s) => s.status !== 'COMPLETED'), [stages]);

  const currentStageIndex = useMemo(() => {
    if (stages.length === 0) return -1;
    const blocked = stages.findIndex(
      (s) =>
        s.status === 'IN_FALLOUT' ||
        s.status === 'BREACHED' ||
        s.status === 'JEOPARDY' ||
        s.status === 'WARNING',
    );
    if (blocked >= 0) return blocked;
    const active = stages.findIndex((s) => s.status === 'IN_PROGRESS' || s.status === 'PAUSED');
    if (active >= 0) return active;
    if (stages.every((s) => s.status === 'COMPLETED')) return stages.length - 1;
    return Math.max(0, stages.findIndex((s) => s.status !== 'COMPLETED'));
  }, [stages]);

  const inspectedStage =
    selectedStageIndex !== null && stages[selectedStageIndex]
      ? stages[selectedStageIndex]
      : currentStageIndex >= 0
        ? stages[currentStageIndex]
        : null;

  const completedCount = stages.filter((s) => s.status === 'COMPLETED').length;
  const stagePhaseCounts = useMemo(() => {
    const counts: Record<'Fulfillment' | 'Provisioning' | 'Billing' | 'Order', number> = {
      Fulfillment: 0,
      Provisioning: 0,
      Billing: 0,
      Order: 0,
    };
    for (const s of stages) {
      const p = classifyMilestonePhase(s.templateId, s.title);
      counts[p.label] += 1;
    }
    return counts;
  }, [stages]);

  const distinctStagePhases = useMemo(
    () =>
      (['Order', 'Fulfillment', 'Provisioning', 'Billing'] as const).filter(
        (k) => stagePhaseCounts[k] > 0,
      ),
    [stagePhaseCounts],
  );

  const visibleStages = useMemo(
    () =>
      stages
        .map((st, idx) => ({ st, idx, phase: classifyMilestonePhase(st.templateId, st.title) }))
        .filter((entry) => stagePhaseFilter === 'ALL' || entry.phase.label === stagePhaseFilter),
    [stages, stagePhaseFilter],
  );

  const progressPct =
    stages.length > 0 ? Math.round((completedCount / stages.length) * 100) : 0;

  const activeFallouts = useMemo(
    () => (syncedTimeline?.fallouts ?? []).filter((f) => f.falloutStatus !== 'RESOLVED'),
    [syncedTimeline],
  );

  // Strictly order-scoped entities for Linked Orders tab & multi-item fallback
  const scopedOrderEntities = useMemo(() => {
    if (!entity) return [];
    const currentRootOrderId = entity.entityKey.includes(':')
      ? entity.entityKey.split(':')[0]
      : entity.entityKey;
    if ((sameOrderTimeline?.orderEntities ?? []).length > 0) {
      return sameOrderTimeline!.orderEntities!;
    }
    return customerEntities.filter(
      (e) =>
        e.entityKey === currentRootOrderId ||
        e.entityKey.startsWith(`${currentRootOrderId}:`),
    );
  }, [entity, sameOrderTimeline, customerEntities]);

  // Multi-item fulfillment + provisioning + billing overviews (from backend itemOverviews or fallback)
  const childItemOverviews = useMemo<OrderItemTrackOverviewDto[]>(() => {
    const rawOverviews = sameOrderTimeline?.itemOverviews ?? [];
    const fromBackend = rawOverviews.filter(
      (o) => (o.entityLevel || '').toUpperCase() === 'ORDER_ITEM',
    );
    if (fromBackend.length > 0) {
      return [...fromBackend].sort((a, b) =>
        a.entityKey.localeCompare(b.entityKey, undefined, { numeric: true }),
      );
    }
    // scopedOrderEntities also carries linked parent-order rows (for the Linked Orders tab). Items must be
    // this order's own, or a companion such as INS-77301 would show its parent's line items.
    const ownRoot = entity ? entity.entityKey.split(':')[0] : '';
    return scopedOrderEntities
      .filter((e) => e.entityKey === ownRoot || e.entityKey.startsWith(`${ownRoot}:`))
      .filter((e) => (e.entityLevel || '').toUpperCase() === 'ORDER_ITEM')
      .sort((a, b) => a.entityKey.localeCompare(b.entityKey, undefined, { numeric: true }))
      .map((e) => {
        const inf = inferFulfillmentFromEntity(e);
        return {
          entityKey: e.entityKey,
          entityLevel: e.entityLevel,
          orderType: e.orderType,
          itemType: e.itemType,
          displayTitle: friendlyEntityTitle(e),
          fulfillmentType: inf.fulfillmentType,
          fulfillmentLabel: inf.fulfillmentLabel,
          storeLocation: inf.storeLocation,
          status: e.status,
          hasActiveFallout: e.hasActiveFallout,
          completedSteps: 0,
          totalSteps: 0,
          currentStepName: null,
          predictedP50At: e.predictedP50At,
          closedAt: e.closedAt,
          tracks: [],
          linkedCompanionKeys: [],
        };
      });
  }, [sameOrderTimeline, scopedOrderEntities]);

  // 005/FR-082: items counted by health; fallouts counted apart (an item in fallout still has a health)
  const itemRollup = useMemo(() => {
    const byHealth: Record<Health, number> = {
      ON_TRACK: 0, AT_RISK: 0, BREACHED: 0, COMPLETED: 0, NOT_STARTED: 0, SKIPPED: 0,
    };
    let falloutItems = 0;
    let shipToHomeCount = 0;
    let inStorePickupCount = 0;
    let digitalCount = 0;

    for (const item of childItemOverviews) {
      byHealth[entityHealth(item)]++;
      if (item.hasActiveFallout || (item.status || '').toUpperCase() === 'IN_FALLOUT') falloutItems++;
      const grp = normalizeFulfillmentGroup(item.fulfillmentType);
      if (grp === 'SHIP_TO_HOME') shipToHomeCount++;
      else if (grp === 'IN_STORE_PICKUP') inStorePickupCount++;
      else digitalCount++;
    }

    return {
      totalItems: childItemOverviews.length,
      byHealth,
      falloutItems,
      shipToHomeCount,
      inStorePickupCount,
      digitalCount,
    };
  }, [childItemOverviews]);

  const groupedChildItems = useMemo(() => {
    const buckets: Record<FulfillmentGroupKey, OrderItemTrackOverviewDto[]> = {
      SHIP_TO_HOME: [],
      IN_STORE_PICKUP: [],
      DIGITAL: [],
    };
    for (const item of childItemOverviews) {
      buckets[normalizeFulfillmentGroup(item.fulfillmentType)].push(item);
    }
    const defs: Array<{ key: FulfillmentGroupKey; title: string }> = [
      { key: 'SHIP_TO_HOME', title: 'Ship to Home' },
      { key: 'IN_STORE_PICKUP', title: 'In-Store Pickup' },
      { key: 'DIGITAL', title: 'Digital & Service' },
    ];
    return defs
      .filter((d) => buckets[d.key].length > 0)
      .map((d) => ({
        key: d.key,
        title: d.title,
        items: buckets[d.key],
      }));
  }, [childItemOverviews]);

  const buildCustomerUpdate = useCallback(() => {
    if (!entity) return '';
    const rootId = entity.entityKey.includes(':')
      ? entity.entityKey.split(':')[0]
      : entity.entityKey;
    const rollupParts: string[] = [];
    for (const h of ['COMPLETED', 'ON_TRACK', 'AT_RISK', 'BREACHED', 'NOT_STARTED'] as Health[]) {
      if (itemRollup.byHealth[h] > 0) rollupParts.push(`${itemRollup.byHealth[h]} ${HEALTH_META[h].label.toLowerCase()}`);
    }
    if (itemRollup.falloutItems > 0) rollupParts.push(`${itemRollup.falloutItems} in fallout`);
    const lines: string[] = [
      `Order #${rootId} Update — ${itemRollup.totalItems} ${
        itemRollup.totalItems === 1 ? 'Item' : 'Items'
      }${rollupParts.length > 0 ? ` (${rollupParts.join(', ')})` : ''}`,
    ];

    for (const grp of groupedChildItems) {
      lines.push('');
      lines.push(
        `${grp.title} (${grp.items.length} ${grp.items.length === 1 ? 'item' : 'items'}):`,
      );
      for (const item of grp.items) {
        const linePart = item.entityKey.includes(':')
          ? item.entityKey.split(':')[1]
          : item.entityKey;
        const st = humanStatusLabel(item.status, item.hasActiveFallout, item.health);
        const storeText = item.storeLocation ? ` · ${item.storeLocation}` : '';
        const etaText = item.closedAt
          ? ` · Completed ${formatShortTime(item.closedAt)}`
          : item.predictedP50At
            ? ` · Est. ${formatShortTime(item.predictedP50At)}`
            : '';
        lines.push(
          `- ${item.displayTitle || prettifyName(item.itemType)} (${linePart}${storeText}) — ${st.label}${etaText}`,
        );
        if (item.tracks.length > 0) {
          for (const tr of item.tracks) {
            lines.push(`  • ${humanTrackCustomerSummary(tr)}`);
          }
        } else if (item.currentStepName) {
          lines.push(`  • Current step: ${item.currentStepName}`);
        }
      }
    }
    return lines.join('\n');
  }, [entity, itemRollup, groupedChildItems]);

  const buildSupportSummary = useCallback(() => {
    if (!entity) return '';
    const title = friendlyEntityTitle(entity);
    const step =
      currentStageIndex >= 0 && stages[currentStageIndex]
        ? `Step ${currentStageIndex + 1} of ${stages.length} (${stages[currentStageIndex].title})`
        : entity.status;
    const falloutLine =
      activeFallouts.length > 0
        ? ` | Blocking Issue: ${activeFallouts[0].errorCode || 'Fallout'} (${activeFallouts[0].falloutStatus}${
            activeFallouts[0].assignedGroup ? `, Queue: ${activeFallouts[0].assignedGroup}` : ''
          })`
        : '';
    const etaLine = entity.closedAt
      ? ` | Completed: ${formatShortTime(entity.closedAt)}`
      : entity.predictedP50At
        ? ` | Est. Completion: ${formatShortTime(entity.predictedP50At)}`
        : '';
    return `Order ${entity.entityKey} (${title}) | Customer: ${entity.customerId || 'N/A'} | Status: ${heroStatus?.label || entity.status} | Progress: ${step}${falloutLine}${etaLine}`;
  }, [entity, currentStageIndex, stages, activeFallouts, heroStatus]);

  // =========================================================================
  // MODE 1: FULL-WIDTH ORDERS DIRECTORY (selectedEntityKey === null)
  // =========================================================================
  if (selectedEntityKey === null) {
    const looksLikeAccountQuery = /^((ACC|CUST)-[A-Z0-9_-]+)$/i.test(searchText.trim());
    const hasItemTypes = (facets?.itemTypes ?? []).length > 0;
    const hasChannels = (facets?.channels ?? []).length > 0;
    const hasRegions = (facets?.regions ?? []).length > 0;
    const hasAccountTypes = (facets?.accountTypes ?? []).length > 0;

    return (
      <div className="space-y-5">
        {/* 1. Clean Page Header */}
        <div className="flex flex-wrap items-start justify-between gap-4">
          <div className="space-y-1">
            <h1 className="font-display text-2xl font-bold tracking-tight text-[#1F1F1F] dark:text-white">
              Orders
            </h1>
            <p className="text-sm text-[#5F6368] dark:text-[#9AA0A6]">
              Search by Order #, Companion ID, Account #, or Milestone, filter by status or date range, and open any order to inspect progress.
            </p>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <DateRangePicker
              value={timeRange}
              onChange={setTimeRange}
              allowAllTime
              loading={isQueueRefreshing}
            />

            <button
              type="button"
              onClick={() => setShowFiltersDrawer((v) => !v)}
              className={`inline-flex items-center gap-1.5 rounded-full border px-3.5 py-1.5 text-xs font-medium transition ${
                showFiltersDrawer || activeFilterCount > 0
                  ? 'border-[#1A73E8]/40 bg-[#D3E3FD] dark:bg-[#004A77] text-[#041E49] dark:text-[#C2E7FF] font-semibold'
                  : 'border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] text-[#444746] dark:text-[#C4C7C5] hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C]'
              }`}
            >
              <SlidersHorizontal className="w-3.5 h-3.5" />
              <span>Filters</span>
              {activeFilterCount > 0 && (
                <span className="inline-flex items-center justify-center min-w-[18px] h-[18px] px-1 rounded-full bg-[#1A73E8] text-white text-[10px] font-bold">
                  {activeFilterCount}
                </span>
              )}
            </button>

            <button
              type="button"
              onClick={() => setShowTimelineBar((v) => !v)}
              className={`inline-flex items-center gap-1.5 rounded-full border px-3.5 py-1.5 text-xs font-medium transition ${
                showTimelineBar
                  ? 'border-[#1A73E8]/40 bg-[#E8F0FE] dark:bg-[#004A77]/70 text-[#1967D2] dark:text-[#C2E7FF] font-semibold'
                  : 'border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] text-[#5F6368] dark:text-[#9AA0A6] hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C]'
              }`}
              title="Show or hide Order Volume Timeline"
            >
              <BarChart3 className="w-3.5 h-3.5" />
              <span>Timeline</span>
            </button>
          </div>
        </div>

        {/* 3. Optional Collapsible Order Volume Timeline (OFF by default) */}
        {showTimelineBar && histogram && histogram.buckets.length > 0 && (
          <div className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] px-5 py-4 shadow-[0_1px_2px_rgba(16,24,40,0.04)] space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
              <div className="flex items-center gap-2.5">
                <span className="font-display font-semibold text-sm text-[#1F1F1F] dark:text-white">
                  Order Volume Timeline
                </span>
                <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2.5 py-0.5 text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6] tabular-nums">
                  {histogram.totalOrders} orders · {histogram.granularity} buckets
                </span>
              </div>
              <div className="flex items-center gap-3 text-[11px] text-[#5F6368] dark:text-[#9AA0A6]">
                <span className="inline-flex items-center gap-1.5">
                  <span className="w-2 h-2 rounded-full bg-[#1E8E3E]" /> Completed
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="w-2 h-2 rounded-full bg-[#1A73E8]" /> Active
                </span>
                <span className="inline-flex items-center gap-1.5">
                  <span className="w-2 h-2 rounded-full bg-[#D93025]" /> Fallout / Risk
                </span>
                {timeRange.preset !== 'all' && (
                  <button
                    type="button"
                    onClick={() => setTimeRange(createPresetRange('all'))}
                    className="text-[#1A73E8] dark:text-[#8AB4F8] hover:underline font-semibold"
                  >
                    Reset Zoom
                  </button>
                )}
              </div>
            </div>

            <div className="flex items-end gap-1.5 h-20 pt-1 overflow-x-auto">
              {(() => {
                const maxCnt = Math.max(1, ...histogram.buckets.map((b) => b.totalCount));
                return histogram.buckets.map((b) => {
                  const heightPct = Math.max(14, Math.round((b.totalCount / maxCnt) * 100));
                  const riskCnt = Math.max(b.falloutCount, b.attentionCount);
                  const riskPct = b.totalCount > 0 ? Math.round((riskCnt / b.totalCount) * 100) : 0;
                  const donePct =
                    b.totalCount > 0 ? Math.round((b.completedCount / b.totalCount) * 100) : 0;
                  const dt = new Date(b.bucketStart);
                  const label =
                    histogram.granularity === 'hour'
                      ? dt.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
                      : dt.toLocaleDateString([], { month: 'short', day: 'numeric' });
                  return (
                    <button
                      key={b.bucketStart}
                      type="button"
                      onClick={() =>
                        setTimeRange({
                          preset: 'custom',
                          from: b.bucketStart,
                          to: b.bucketEnd,
                          label: `${label} (${histogram.granularity})`,
                        })
                      }
                      className="flex-1 min-w-[26px] h-full flex flex-col justify-end items-center group"
                      title={`${label}: ${b.totalCount} total (${b.completedCount} completed, ${riskCnt} risk/fallout) — click to zoom`}
                    >
                      <div
                        className="w-full max-w-[34px] rounded-t-lg overflow-hidden flex flex-col justify-end bg-[#1A73E8]/85 group-hover:ring-2 group-hover:ring-[#1A73E8]/50 transition"
                        style={{ height: `${heightPct}%` }}
                      >
                        {riskPct > 0 && (
                          <div className="w-full bg-[#D93025]" style={{ height: `${riskPct}%` }} />
                        )}
                        {donePct > 0 && (
                          <div className="w-full bg-[#1E8E3E]" style={{ height: `${donePct}%` }} />
                        )}
                      </div>
                      <span className="mt-1.5 text-[10px] font-mono text-[#5F6368] dark:text-[#9AA0A6] group-hover:text-[#1F1F1F] dark:group-hover:text-white truncate max-w-full">
                        {label}
                      </span>
                    </button>
                  );
                });
              })()}
            </div>
          </div>
        )}

        {/* 2 & 4. Full-Width M3 Orders Directory Card */}
        <div className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] shadow-[0_1px_2px_rgba(16,24,40,0.04)]">
          {/* Single Calm Toolbar Row */}
          <div className="px-5 py-4 border-b border-[#E0E6F0]/80 dark:border-[#333639] space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-3">
              {/* Left: Wide Pill Search Input + Prominent Milestone Picker */}
              <div className="flex flex-wrap items-center gap-2 flex-1 min-w-[280px]">
                <div className="relative flex-1 min-w-[230px] max-w-lg">
                  <Search className="w-4 h-4 text-[#5F6368] dark:text-[#9AA0A6] absolute left-3.5 top-1/2 -translate-y-1/2 pointer-events-none" />
                  <input
                    type="text"
                    value={searchText}
                    onChange={(e) => setSearchText(e.target.value)}
                    placeholder="Search Order #, Companion ID (INS-..., TRD-...), Account #, or Order Type..."
                    className="w-full rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] border border-transparent focus:border-[#1A73E8] dark:focus:border-[#8AB4F8] focus:bg-white dark:focus:bg-[#131314] pl-10 pr-9 py-2 text-xs text-[#1F1F1F] dark:text-[#E3E3E3] placeholder:text-[#5F6368] dark:placeholder:text-[#9AA0A6] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/20 transition"
                  />
                  {searchText && (
                    <button
                      type="button"
                      onClick={() => setSearchText('')}
                      className="absolute right-3 top-1/2 -translate-y-1/2 text-[#5F6368] hover:text-[#1F1F1F] dark:hover:text-white"
                      aria-label="Clear search"
                    >
                      <X className="w-3.5 h-3.5" />
                    </button>
                  )}
                </div>

                {/* First-Class Searchable Milestone Picker Pill + Popover */}
                <div ref={milestonePickerRef} className="relative shrink-0">
                  <button
                    type="button"
                    onClick={() => setMilestonePickerOpen((v) => !v)}
                    aria-expanded={milestonePickerOpen}
                    aria-haspopup="listbox"
                    className={`inline-flex items-center gap-1.5 rounded-full border px-3.5 py-2 text-xs transition max-w-[260px] ${
                      milestoneFilter
                        ? 'border-[#1A73E8]/35 bg-[#D3E3FD] dark:bg-[#004A77] text-[#041E49] dark:text-[#C2E7FF] font-semibold'
                        : 'border-transparent bg-[#F0F4F9] dark:bg-[#282A2C] text-[#444746] dark:text-[#C4C7C5] hover:bg-[#E8F0FE] dark:hover:bg-[#333639] font-medium'
                    }`}
                    title={
                      milestoneFilter
                        ? `Filtering orders by milestone: ${selectedMilestoneDisplayName} (${milestoneFilter})`
                        : 'Find orders currently at or having reached a specific milestone'
                    }
                  >
                    <Flag className="w-3.5 h-3.5 shrink-0" />
                    <span className="truncate">
                      {milestoneFilter
                        ? selectedMilestoneDisplayName
                        : 'Milestone: All'}
                    </span>
                    <ChevronDown
                      className={`w-3.5 h-3.5 shrink-0 opacity-75 transition-transform ${
                        milestonePickerOpen ? 'rotate-180' : ''
                      }`}
                    />
                  </button>

                  {milestonePickerOpen && (
                    <div
                      role="dialog"
                      aria-label="Filter by milestone"
                      className="absolute left-0 mt-2 w-[330px] sm:w-[380px] rounded-2xl border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] shadow-[0_12px_32px_rgba(16,24,40,0.14)] dark:shadow-[0_12px_32px_rgba(0,0,0,0.45)] z-40 overflow-hidden"
                    >
                      {/* Popover Search Input */}
                      <div className="p-3 border-b border-[#EEF2F7] dark:border-[#2C2F33] bg-[#F8FAFD] dark:bg-[#131314]/60">
                        <div className="relative">
                          <Search className="w-3.5 h-3.5 text-[#5F6368] dark:text-[#9AA0A6] absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
                          <input
                            ref={milestoneSearchInputRef}
                            type="text"
                            value={milestoneQuery}
                            onChange={(e) => setMilestoneQuery(e.target.value)}
                            onKeyDown={(e) => {
                              if (e.key === 'Enter') {
                                e.preventDefault();
                                const trimmed = milestoneQuery.trim();
                                if (!trimmed) {
                                  setMilestoneFilter(undefined);
                                  setMilestoneStatusFilter('ANY');
                                  setMilestonePickerOpen(false);
                                  return;
                                }
                                const exact = filteredMilestoneFacets.find(
                                  (m) =>
                                    m.templateId.toLowerCase() === trimmed.toLowerCase() ||
                                    m.displayName.toLowerCase() === trimmed.toLowerCase(),
                                );
                                if (exact) {
                                  setMilestoneFilter(exact.templateId);
                                } else if (filteredMilestoneFacets.length === 1) {
                                  setMilestoneFilter(filteredMilestoneFacets[0].templateId);
                                } else {
                                  setMilestoneFilter(trimmed);
                                }
                                setMilestonePickerOpen(false);
                              }
                            }}
                            placeholder="Filter milestones by name or ID (Enter to search)..."
                            className="w-full rounded-full bg-white dark:bg-[#282A2C] border border-[#DDE3EA] dark:border-[#3C4043] pl-8 pr-8 py-1.5 text-xs text-[#1F1F1F] dark:text-[#E3E3E3] placeholder:text-[#80868B] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/25 focus:border-[#1A73E8] transition"
                          />
                          {milestoneQuery && (
                            <button
                              type="button"
                              onClick={() => setMilestoneQuery('')}
                              className="absolute right-2.5 top-1/2 -translate-y-1/2 text-[#5F6368] hover:text-[#1F1F1F] dark:hover:text-white"
                              aria-label="Clear milestone search"
                            >
                              <X className="w-3.5 h-3.5" />
                            </button>
                          )}
                        </div>
                      </div>

                      {/* Milestone Facet List */}
                      <div className="max-h-72 overflow-y-auto py-1.5">
                        <button
                          type="button"
                          onClick={() => {
                            setMilestoneFilter(undefined);
                            setMilestoneStatusFilter('ANY');
                            setMilestoneQuery('');
                            setMilestonePickerOpen(false);
                          }}
                          className={`w-full px-3.5 py-2 text-left text-xs flex items-center justify-between gap-2 transition ${
                            !milestoneFilter
                              ? 'bg-[#E8F0FE]/80 dark:bg-[#004A77]/50 text-[#041E49] dark:text-[#C2E7FF] font-semibold'
                              : 'text-[#1F1F1F] dark:text-[#E3E3E3] hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C]'
                          }`}
                        >
                          <span className="inline-flex items-center gap-2">
                            <Layers className="w-3.5 h-3.5 text-[#5F6368] dark:text-[#9AA0A6]" />
                            <span>All Milestones</span>
                          </span>
                          {!milestoneFilter && <Check className="w-3.5 h-3.5 text-[#1A73E8] dark:text-[#8AB4F8]" />}
                        </button>

                        {filteredMilestoneFacets.length === 0 ? (
                          <div className="px-4 py-5 text-center text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                            {milestoneQuery.trim()
                              ? `No preset milestones match "${milestoneQuery.trim()}".`
                              : 'No milestone facets available yet. Type any milestone name or ID and press Enter.'}
                          </div>
                        ) : (
                          filteredMilestoneFacets.map((m) => {
                            const isSelected =
                              milestoneFilter?.toLowerCase() === m.templateId.toLowerCase();
                            const friendly = m.displayName || prettifyName(m.templateId);
                            return (
                              <button
                                key={m.templateId}
                                type="button"
                                onClick={() => {
                                  setMilestoneFilter(m.templateId);
                                  setMilestonePickerOpen(false);
                                }}
                                className={`w-full px-3.5 py-2 text-left flex items-center justify-between gap-3 transition ${
                                  isSelected
                                    ? 'bg-[#D3E3FD]/70 dark:bg-[#004A77]/70'
                                    : 'hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C]'
                                }`}
                              >
                                <div className="min-w-0 flex-1">
                                  <div className="flex items-center gap-1.5">
                                    {isSelected && (
                                      <Check className="w-3.5 h-3.5 text-[#1A73E8] dark:text-[#8AB4F8] shrink-0" />
                                    )}
                                    <span className="text-xs font-semibold text-[#1F1F1F] dark:text-white truncate">
                                      {friendly}
                                    </span>
                                  </div>
                                  <div className="mt-0.5 flex items-center gap-1.5 text-[10px] text-[#5F6368] dark:text-[#9AA0A6]">
                                    {m.domain && (
                                      <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-1.5 py-0.5 font-medium text-[#444746] dark:text-[#C4C7C5]">
                                        {prettifyName(m.domain)}
                                      </span>
                                    )}
                                    <span className="font-mono truncate">{m.templateId}</span>
                                  </div>
                                </div>

                                <div className="flex flex-col items-end gap-0.5 shrink-0">
                                  {m.activeCount > 0 ? (
                                    <span className="rounded-full bg-[#E8F0FE] dark:bg-[#004A77] px-2 py-0.5 text-[10px] font-semibold tabular-nums text-[#1967D2] dark:text-[#C2E7FF]">
                                      {m.activeCount.toLocaleString()} active
                                    </span>
                                  ) : (
                                    <span className="text-[10px] tabular-nums text-[#80868B]">
                                      0 active
                                    </span>
                                  )}
                                  <span className="text-[10px] tabular-nums text-[#5F6368] dark:text-[#9AA0A6]">
                                    {m.totalCount.toLocaleString()} total
                                  </span>
                                </div>
                              </button>
                            );
                          })
                        )}
                      </div>

                      {/* Custom Milestone Search Shortcut */}
                      {milestoneQuery.trim() && (
                        <div className="p-2 border-t border-[#EEF2F7] dark:border-[#2C2F33] bg-[#F8FAFD] dark:bg-[#131314]/60">
                          <button
                            type="button"
                            onClick={() => {
                              setMilestoneFilter(milestoneQuery.trim());
                              setMilestonePickerOpen(false);
                            }}
                            className="w-full rounded-xl px-3 py-1.5 text-left text-xs font-medium text-[#1967D2] dark:text-[#8AB4F8] hover:bg-[#E8F0FE] dark:hover:bg-[#004A77]/60 flex items-center justify-between gap-2 transition"
                          >
                            <span className="truncate">
                              Search milestone matching &ldquo;{milestoneQuery.trim()}&rdquo;
                            </span>
                            <span className="font-mono text-[10px] opacity-75 shrink-0">↵</span>
                          </button>
                        </div>
                      )}
                    </div>
                  )}
                </div>

                {looksLikeAccountQuery && (
                  <button
                    type="button"
                    onClick={() => {
                      const acct = searchText.trim().toUpperCase();
                      setAccountIdFilter(acct);
                      setSearchText('');
                    }}
                    className="inline-flex items-center gap-1.5 rounded-full bg-[#D3E3FD] dark:bg-[#004A77] hover:bg-[#C2E7FF] dark:hover:bg-[#005B91] px-3 py-1.5 text-xs font-semibold text-[#041E49] dark:text-[#C2E7FF] transition shrink-0"
                  >
                    <User className="w-3.5 h-3.5" />
                    Filter to Account #{searchText.trim().toUpperCase()}
                  </button>
                )}
              </div>

              {/* Right: Order Scope Segmented Pills + Status Filter Pills + Subtle Refresh */}
              <div className="flex flex-wrap items-center gap-2">
                <ScopeToggle value={journeyRoleFilter} onChange={setJourneyRoleFilter} ariaLabel="Order scope" />

                <div className="flex flex-wrap items-center gap-1.5">
                  {(
                    [
                      { id: 'ALL', label: 'All', title: 'Every order' },
                      { id: 'OPEN', label: 'In flight', title: 'Not yet completed or cancelled' },
                      { id: 'ON_TRACK', label: 'On track', title: 'Running within every deadline' },
                      { id: 'AT_RISK', label: 'At risk', title: 'Passed a warning or jeopardy time, not yet a breach deadline' },
                      { id: 'BREACHED', label: 'Breached', title: 'A running milestone passed its breach deadline' },
                      { id: 'COMPLETED', label: 'Completed', title: 'Finished' },
                      { id: 'FALLOUT', label: 'Fallout', title: 'An open fallout, whatever the state' },
                    ] as const
                  ).map((pill) => {
                    const active = statusQuickFilter === pill.id;
                    return (
                      <button
                        key={pill.id}
                        type="button"
                        title={pill.title}
                        onClick={() => {
                          setStatusQuickFilter(pill.id);
                          if (pill.id !== 'ALL') setExtraStatusFilter(undefined);
                        }}
                        className={`m3-chip ${active ? 'm3-chip-active' : 'm3-chip-idle'}`}
                      >
                        {active && <Check className="w-3 h-3 shrink-0" />}
                        {pill.label}
                      </button>
                    );
                  })}

                  <span className="h-4 w-px bg-[#DDE3EA] dark:bg-[#3C4043] mx-0.5" />
                  {SLA_OUTCOME_PILLS.map((pill) => {
                    const active = slaOutcomeFilter === pill.id;
                    return (
                      <button
                        key={pill.id}
                        type="button"
                        title={pill.title}
                        aria-pressed={active}
                        onClick={() => setSlaOutcomeFilter(active ? '' : pill.id)}
                        className={`m3-chip ${active ? 'm3-chip-active' : 'm3-chip-idle'}`}
                      >
                        {active && <Check className="w-3 h-3 shrink-0" />}
                        {pill.label}
                      </button>
                    );
                  })}

                  <button
                    type="button"
                    onClick={() => void loadQueue()}
                    disabled={isQueueRefreshing}
                    className="ml-0.5 w-8 h-8 rounded-full hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C] flex items-center justify-center text-[#5F6368] dark:text-[#9AA0A6] hover:text-[#1F1F1F] dark:hover:text-white transition disabled:opacity-50"
                    title="Refresh orders"
                    aria-label="Refresh orders"
                  >
                    <RefreshCw className={`w-3.5 h-3.5 ${isQueueRefreshing ? 'animate-spin' : ''}`} />
                  </button>
                </div>
              </div>
            </div>

            {/* Contextual Milestone State Pills (Progressive Disclosure — only when a Milestone is selected) */}
            {milestoneFilter && (
              <div className="rounded-2xl bg-[#F0F4F9] dark:bg-[#282A2C]/90 border border-[#D3E3FD] dark:border-[#004A77]/70 px-3.5 py-2 flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="inline-flex items-center gap-1.5 text-xs font-semibold text-[#041E49] dark:text-[#C2E7FF] mr-1">
                    <Flag className="w-3.5 h-3.5 text-[#1A73E8] dark:text-[#8AB4F8]" />
                    <span>{selectedMilestoneDisplayName}</span>
                  </span>

                  <span className="h-4 w-px bg-[#DDE3EA] dark:bg-[#3C4043] mx-0.5 hidden sm:inline-block" />

                  {MILESTONE_STATE_PILLS.map((pill) => {
                    const active = milestoneStatusFilter === pill.id;
                    return (
                      <button
                        key={pill.id}
                        type="button"
                        onClick={() => setMilestoneStatusFilter(pill.id)}
                        className={`inline-flex items-center gap-1 rounded-full px-2.5 py-1 text-[11px] font-medium transition ${
                          active
                            ? 'bg-[#D3E3FD] dark:bg-[#004A77] text-[#041E49] dark:text-[#C2E7FF] font-semibold'
                            : 'bg-white/80 dark:bg-[#1E1F20] text-[#444746] dark:text-[#C4C7C5] hover:bg-[#E8F0FE] dark:hover:bg-[#333639]'
                        }`}
                      >
                        {active && <Check className="w-3 h-3 shrink-0" />}
                        {pill.label}
                      </button>
                    );
                  })}

                  {milestoneStatusFilter !== 'ANY' &&
                    !MILESTONE_STATE_PILLS.some((p) => p.id === milestoneStatusFilter) && (
                      <span className="inline-flex items-center gap-1 rounded-full bg-[#D3E3FD] dark:bg-[#004A77] text-[#041E49] dark:text-[#C2E7FF] px-2.5 py-1 text-[11px] font-semibold">
                        <Check className="w-3 h-3 shrink-0" />
                        {prettifyName(milestoneStatusFilter)}
                      </span>
                    )}
                </div>

                <button
                  type="button"
                  onClick={() => {
                    setMilestoneFilter(undefined);
                    setMilestoneStatusFilter('ANY');
                    setMilestoneQuery('');
                  }}
                  className="inline-flex items-center gap-1 rounded-full bg-white/90 dark:bg-[#1E1F20] hover:bg-[#FCE8E6] dark:hover:bg-[#3C1919] px-2.5 py-1 text-[11px] font-medium text-[#5F6368] dark:text-[#C4C7C5] hover:text-[#C5221F] dark:hover:text-[#F28B82] transition"
                >
                  <X className="w-3 h-3" />
                  Clear milestone
                </button>
              </div>
            )}

            {/* Collapsible Data-Driven Filters Drawer */}
            {showFiltersDrawer && (
              <div className="rounded-2xl bg-[#F8FAFD] dark:bg-[#131314] border border-[#E0E6F0]/80 dark:border-[#333639] p-4 space-y-3">
                <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 xl:grid-cols-6 gap-3">
                  {/* Order Type */}
                  <label className="block space-y-1">
                    <span className="text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6]">
                      Order Type
                    </span>
                    <select
                      value={orderTypeFilter ?? ''}
                      onChange={(e) => setOrderTypeFilter(e.target.value || undefined)}
                      className="w-full rounded-xl border border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] px-3 py-1.5 text-xs text-[#1F1F1F] dark:text-[#E3E3E3] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/25"
                    >
                      <option value="">All Order Types</option>
                      <option value="SALES">SALES</option>
                      <option value="CHANGE">CHANGE</option>
                      {(facets?.orderTypes ?? [])
                        .filter((ot) => ot !== 'SALES' && ot !== 'CHANGE')
                        .map((ot) => (
                          <option key={ot} value={ot}>
                            {ot}
                          </option>
                        ))}
                    </select>
                  </label>

                  {/* Strictly data-driven Item Type */}
                  {hasItemTypes && (
                    <label className="block space-y-1">
                      <span className="text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6]">
                        Item Type
                      </span>
                      <select
                        value={itemTypeFilter ?? ''}
                        onChange={(e) => setItemTypeFilter(e.target.value || undefined)}
                        className="w-full rounded-xl border border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] px-3 py-1.5 text-xs text-[#1F1F1F] dark:text-[#E3E3E3] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/25"
                      >
                        <option value="">All Item Types</option>
                        {(facets?.itemTypes ?? []).map((it) => (
                          <option key={it} value={it}>
                            {prettifyName(it)}
                          </option>
                        ))}
                      </select>
                    </label>
                  )}

                  {/* Strictly data-driven Channel */}
                  {hasChannels && (
                    <label className="block space-y-1">
                      <span className="text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6]">
                        Channel
                      </span>
                      <select
                        value={channelFilter ?? ''}
                        onChange={(e) => setChannelFilter(e.target.value || undefined)}
                        className="w-full rounded-xl border border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] px-3 py-1.5 text-xs text-[#1F1F1F] dark:text-[#E3E3E3] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/25"
                      >
                        <option value="">All Channels</option>
                        {(facets?.channels ?? []).map((c) => (
                          <option key={c} value={c}>
                            {c}
                          </option>
                        ))}
                      </select>
                    </label>
                  )}

                  {/* Strictly data-driven Region */}
                  {hasRegions && (
                    <label className="block space-y-1">
                      <span className="text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6]">
                        Region
                      </span>
                      <select
                        value={regionFilter ?? ''}
                        onChange={(e) => setRegionFilter(e.target.value || undefined)}
                        className="w-full rounded-xl border border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] px-3 py-1.5 text-xs text-[#1F1F1F] dark:text-[#E3E3E3] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/25"
                      >
                        <option value="">All Regions</option>
                        {(facets?.regions ?? []).map((r) => (
                          <option key={r} value={r}>
                            {r}
                          </option>
                        ))}
                      </select>
                    </label>
                  )}

                  {/* Strictly data-driven Account Type */}
                  {hasAccountTypes && (
                    <label className="block space-y-1">
                      <span className="text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6]">
                        Account Type
                      </span>
                      <select
                        value={accountTypeFilter ?? ''}
                        onChange={(e) => setAccountTypeFilter(e.target.value || undefined)}
                        className="w-full rounded-xl border border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] px-3 py-1.5 text-xs text-[#1F1F1F] dark:text-[#E3E3E3] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/25"
                      >
                        <option value="">All Account Types</option>
                        {(facets?.accountTypes ?? []).map((at) => (
                          <option key={at} value={at}>
                            {at}
                          </option>
                        ))}
                      </select>
                    </label>
                  )}

                  {/* Sort */}
                  <label className="block space-y-1">
                    <span className="text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6]">
                      Sort By
                    </span>
                    <select
                      value={sortBy}
                      onChange={(e) => setSortBy(e.target.value as typeof sortBy)}
                      className="w-full rounded-xl border border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] px-3 py-1.5 text-xs text-[#1F1F1F] dark:text-[#E3E3E3] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/25"
                    >
                      <option value="attention">Needs action first</option>
                      <option value="newest">Newest</option>
                      <option value="oldest">Oldest</option>
                    </select>
                  </label>
                </div>

                <div className="flex items-center justify-end gap-2 pt-1">
                  <button
                    type="button"
                    onClick={resetAllFilters}
                    className="rounded-full px-3 py-1 text-xs font-medium text-[#5F6368] dark:text-[#9AA0A6] hover:bg-[#E8EEF7] dark:hover:bg-[#282A2C] hover:text-[#1F1F1F] dark:hover:text-white transition"
                  >
                    Reset
                  </button>
                </div>
              </div>
            )}

            <div className="px-5 pb-2">
              <ActiveFilterChips
                onReset={() => {
                  setSearchText('');
                  resetAllFilters();
                }}
                filters={[
                  journeyRoleFilter !== 'ALL' && { key: 'scope', label: 'Orders', value: scopeLabel(journeyRoleFilter), onRemove: () => setJourneyRoleFilter('ALL') },
                  orderFamilyFilter && { key: 'family', label: 'Order family', value: orderFamilyFilter, onRemove: () => setOrderFamilyFilter(undefined) },
                  orderTypeFilter && { key: 'type', label: 'Order type', value: orderTypeFilter, onRemove: () => setOrderTypeFilter(undefined) },
                  itemTypeFilter && { key: 'item', label: 'Item type', value: itemTypeFilter, onRemove: () => setItemTypeFilter(undefined) },
                  channelFilter && { key: 'channel', label: 'Channel', value: channelFilter, onRemove: () => setChannelFilter(undefined) },
                  regionFilter && { key: 'region', label: 'Region', value: regionFilter, onRemove: () => setRegionFilter(undefined) },
                  accountTypeFilter && { key: 'account', label: 'Account type', value: accountTypeFilter, onRemove: () => setAccountTypeFilter(undefined) },
                  accountIdFilter && { key: 'accountId', label: 'Account', value: accountIdFilter, onRemove: () => setAccountIdFilter(undefined) },
                  errorCodeFilter && { key: 'error', label: 'Error code', value: errorCodeFilter, onRemove: () => setErrorCodeFilter(undefined) },
                  assignedQueueFilter && { key: 'queue', label: 'Queue', value: assignedQueueFilter, onRemove: () => setAssignedQueueFilter(undefined) },
                  milestoneFilter && {
                    key: 'milestone',
                    label: 'Milestone',
                    value: milestoneStatusFilter !== 'ANY' ? `${milestoneFilter} · ${milestoneStatusFilter.replace(/_/g, ' ').toLowerCase()}` : milestoneFilter,
                    onRemove: () => {
                      setMilestoneFilter(undefined);
                      setMilestoneStatusFilter('ANY');
                    },
                  },
                  slaOutcomeFilter && {
                    key: 'slaOutcome',
                    label: 'SLA',
                    value: SLA_OUTCOME_PILLS.find((p) => p.id === slaOutcomeFilter)?.label ?? slaOutcomeFilter,
                    onRemove: () => setSlaOutcomeFilter(''),
                  },
                  extraStatusFilter && { key: 'xstatus', label: 'Status', value: ({ AT_RISK: 'At risk', STUCK: 'Stuck', NOT_STARTED: 'Not started' } as Record<string, string>)[extraStatusFilter] ?? extraStatusFilter, onRemove: () => setExtraStatusFilter(undefined) },
                  dimKeyFilter && dimValFilter ? { key: 'dim', label: dimKeyFilter, value: dimValFilter, onRemove: () => { setDimKeyFilter(undefined); setDimValFilter(undefined); } } : false,
                ].filter((f): f is ActiveFilter => Boolean(f))}
              />
            </div>


          </div>

          {/* Breathable Full-Width Orders Table */}
          <RefreshingOverlay
            visible={isQueueRefreshing && queueItems.length > 0}
            title={`Refreshing orders (${timeRange.label})...`}
            subtitle="Updating filtered order directory"
            overlayRadiusClass="rounded-none"
            cardTopPaddingClass="pt-12 sm:pt-16"
          >
            <div className="overflow-x-auto">
              <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-[#E0E6F0]/80 dark:border-[#333639] bg-[#F8FAFD]/70 dark:bg-[#131314]/40 text-[11px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
                  <th className="py-3 px-5">Order #</th>
                  <th className="py-3 px-4">Item / Type</th>
                  <th className="py-3 px-4">Customer Account #</th>
                  <th className="py-3 px-4">Status</th>
                  <th className="py-3 px-4">Placed</th>
                  <th className="py-3 px-4">Est. Completion</th>
                  <th className="py-3 px-5 text-right">Action</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-[#E0E6F0]/60 dark:divide-[#333639]/70 text-xs">
                {groupedOrders.length === 0 ? (
                  <tr>
                    <td colSpan={7} className="py-16 px-5 text-center">
                      <div className="text-sm font-medium text-[#444746] dark:text-[#C4C7C5]">
                        {queueLoading ? 'Loading orders...' : 'No orders match your current filters.'}
                      </div>
                      {!queueLoading &&
                        (activeFilterChips.length > 0 ||
                          activeFilterCount > 0 ||
                          searchText ||
                          statusQuickFilter !== 'ALL') && (
                          <button
                            type="button"
                            onClick={() => {
                              setSearchText('');
                              resetAllFilters();
                            }}
                            className="mt-3 inline-flex items-center gap-1.5 rounded-full bg-[#D3E3FD] dark:bg-[#004A77] px-4 py-1.5 text-xs font-semibold text-[#041E49] dark:text-[#C2E7FF] hover:bg-[#C2E7FF] transition"
                          >
                            Clear all filters
                          </button>
                        )}
                    </td>
                  </tr>
                ) : (
                  groupedOrders.map((grp) => {
                    const primaryEntity = grp.root ?? grp.children[0];
                    if (!primaryEntity) return null;
                    const grpStatus = humanStatusLabel('', grp.hasFallout, grp.worstHealth);
                    const hasExpandableItems =
                      (grp.root !== null && grp.children.length > 0) || grp.children.length > 1;
                    const isExpanded = Boolean(expandedOrders[grp.orderId]);
                    const lineCount = grp.children.length;
                    const singleLineTag =
                      !grp.root && grp.children.length === 1 && primaryEntity.entityKey.includes(':')
                        ? primaryEntity.entityKey.split(':')[1]
                        : null;
                    const etaDisplay = primaryEntity.closedAt
                      ? formatDayTime(primaryEntity.closedAt)
                      : primaryEntity.predictedP50At
                        ? formatDayTime(primaryEntity.predictedP50At)
                        : '—';
                    const companionOf = companionParentOrderId(primaryEntity.entityKey, primaryEntity.journeyId);
                    const matchedMs: MatchedMilestoneDto | null =
                      primaryEntity.matchedMilestone ??
                      grp.children.find((c) => c.matchedMilestone)?.matchedMilestone ??
                      null;
                    const matchedMsMeta = matchedMs
                      ? matchedMilestoneStatusMeta(matchedMs)
                      : null;

                    return (
                      <React.Fragment key={grp.orderId}>
                        <tr
                          onClick={() => openOrder(primaryEntity.entityKey, grp.customerId)}
                          className="cursor-pointer hover:bg-[#F8FAFD] dark:hover:bg-[#282A2C]/60 transition group"
                        >
                          <td className="py-3.5 px-5 whitespace-nowrap">
                            <div className="flex items-center gap-2">
                              {hasExpandableItems ? (
                                <button
                                  type="button"
                                  onClick={(e) => {
                                    e.stopPropagation();
                                    setExpandedOrders((prev) => ({
                                      ...prev,
                                      [grp.orderId]: !prev[grp.orderId],
                                    }));
                                  }}
                                  className="w-6 h-6 -ml-1.5 rounded-full hover:bg-[#E8EEF7] dark:hover:bg-[#333639] flex items-center justify-center text-[#5F6368] dark:text-[#9AA0A6] transition"
                                  aria-label={isExpanded ? 'Collapse line items' : 'Expand line items'}
                                  title={isExpanded ? 'Hide line items' : 'Show line items'}
                                >
                                  {isExpanded ? (
                                    <ChevronDown className="w-4 h-4" />
                                  ) : (
                                    <ChevronRight className="w-4 h-4" />
                                  )}
                                </button>
                              ) : (
                                <span className="w-4 inline-block" />
                              )}

                              <span className="font-mono text-[13px] font-semibold text-[#1F1F1F] dark:text-white group-hover:text-[#1A73E8] dark:group-hover:text-[#8AB4F8] transition">
                                {grp.orderId}
                              </span>

                              {lineCount > 0 && (
                                <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2 py-0.5 text-[10px] font-semibold text-[#444746] dark:text-[#C4C7C5]">
                                  {lineCount} {lineCount === 1 ? 'item' : 'items'}
                                </span>
                              )}

                              {singleLineTag && (
                                <span className="rounded-full bg-[#F3E8FD] dark:bg-[#2D1B3E] px-2 py-0.5 text-[10px] font-mono font-medium text-[#7627BB] dark:text-[#D7AEFB]">
                                  {singleLineTag}
                                </span>
                              )}
                            </div>
                            {companionOf && (
                              <button
                                type="button"
                                onClick={(e) => {
                                  e.stopPropagation();
                                  openOrder(companionOf, grp.customerId);
                                }}
                                className="mt-1 ml-[22px] inline-flex items-center gap-1 text-xs text-[#1967D2] dark:text-[#8AB4F8] hover:underline"
                                title={`This is a companion order created for ${companionOf}. Open the customer journey.`}
                              >
                                ↳ Companion of <span className="font-mono">{companionOf}</span>
                              </button>
                            )}
                          </td>

                          <td className="py-3.5 px-4">
                            <div className="font-medium text-[#1F1F1F] dark:text-[#E3E3E3]">
                              {friendlyEntityTitle(primaryEntity)}
                            </div>
                            {primaryEntity.orderType && (
                              <div className="text-[11px] text-[#5F6368] dark:text-[#9AA0A6] mt-0.5">
                                {primaryEntity.orderType}
                                {primaryEntity.channel ? ` · ${prettifyName(primaryEntity.channel)}` : ''}
                              </div>
                            )}
                            {matchedMs && matchedMsMeta && (
                              <div className="mt-1.5 flex flex-wrap items-center gap-1.5">
                                <span
                                  className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[11px] font-medium ${matchedMsMeta.pillClass}`}
                                  title={`Matched milestone: ${matchedMs.displayName || matchedMs.templateId} (${matchedMs.templateId}) · ${matchedMs.status}${matchedMs.lastErrorCode ? ` · Error: ${matchedMs.lastErrorCode}` : ''}`}
                                >
                                  <Flag className="w-3 h-3 shrink-0 opacity-80" />
                                  <span className="font-semibold">
                                    {matchedMs.displayName || prettifyName(matchedMs.templateId)}
                                  </span>
                                  <span className="opacity-50">·</span>
                                  <span className="inline-flex items-center gap-1">
                                    <span className={`w-1.5 h-1.5 rounded-full ${matchedMsMeta.dotClass}`} />
                                    {matchedMsMeta.label}
                                  </span>
                                </span>
                                {matchedMs.slaOutcome && (
                                  <span className="inline-flex items-center rounded-full bg-[#FCE8E6] dark:bg-[#3C1919] px-2 py-0.5 text-[10px] font-semibold text-[#C5221F] dark:text-[#F28B82]">
                                    {matchedMs.slaOutcome === 'COMPLETED_LATE'
                                      ? `Completed ${formatLateBy(matchedMs.lateByMs)} late`
                                      : `Breached${matchedMs.slaBreachAt ? ` since ${new Date(matchedMs.slaBreachAt).toLocaleString()}` : ''} · still open`}
                                  </span>
                                )}
                                {matchedMs.lastErrorCode && (
                                  <span className="inline-flex items-center rounded-full bg-[#FCE8E6] dark:bg-[#3C1919] px-2 py-0.5 font-mono text-[10px] font-semibold text-[#C5221F] dark:text-[#F28B82]">
                                    {matchedMs.lastErrorCode}
                                  </span>
                                )}
                              </div>
                            )}
                          </td>

                          <td className="py-3.5 px-4 whitespace-nowrap">
                            {grp.customerId ? (
                              <button
                                type="button"
                                onClick={(e) => {
                                  e.stopPropagation();
                                  setAccountIdFilter(grp.customerId || undefined);
                                }}
                                className="inline-flex items-center gap-1.5 rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] hover:bg-[#D3E3FD] dark:hover:bg-[#004A77] px-2.5 py-1 font-mono text-[11px] font-medium text-[#1967D2] dark:text-[#8AB4F8] transition"
                                title={`Filter orders to Account #${grp.customerId}`}
                              >
                                <User className="w-3 h-3 opacity-80" />
                                {grp.customerId}
                              </button>
                            ) : companionOf ? (
                              <span className="text-xs text-[#5F6368] dark:text-[#9AA0A6]" title="Companion orders often carry no customer id; the customer is on the parent order.">
                                via <span className="font-mono">{companionOf}</span>
                              </span>
                            ) : (
                              <span className="text-[#5F6368] dark:text-[#9AA0A6]">—</span>
                            )}
                          </td>

                          <td className="py-3.5 px-4 whitespace-nowrap">
                            <span
                              className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[11px] font-semibold ${grpStatus.badgeClass}`}
                            >
                              <span className={`w-1.5 h-1.5 rounded-full ${grpStatus.dotClass}`} />
                              {grpStatus.label}
                            </span>
                            {grpStatus.fallout && <FalloutBadge />}
                          </td>

                          <td className="py-3.5 px-4 whitespace-nowrap font-mono text-[11px] tabular-nums text-[#5F6368] dark:text-[#9AA0A6]">
                            {primaryEntity.createdAt ? formatDayTime(primaryEntity.createdAt) : '—'}
                          </td>

                          <td className="py-3.5 px-4 whitespace-nowrap font-mono text-[11px] tabular-nums text-[#444746] dark:text-[#C4C7C5]">
                            {etaDisplay}
                          </td>

                          <td className="py-3.5 px-5 text-right whitespace-nowrap">
                            <span className="inline-flex items-center gap-1 text-xs font-semibold text-[#1A73E8] dark:text-[#8AB4F8] group-hover:translate-x-0.5 transition-transform">
                              Track
                              <ArrowRight className="w-3.5 h-3.5" />
                            </span>
                          </td>
                        </tr>

                        {/* Inline Expandable Line Items */}
                        {isExpanded &&
                          grp.children.map((child) => {
                            const childStatus = humanStatusLabel(
                              child.status,
                              child.hasActiveFallout,
                              child.health,
                            );
                            const linePart = child.entityKey.includes(':')
                              ? child.entityKey.split(':')[1]
                              : child.entityKey;
                            const childEta = child.closedAt
                              ? formatShortTime(child.closedAt)
                              : child.predictedP50At
                                ? formatShortTime(child.predictedP50At)
                                : '—';

                            return (
                              <tr
                                key={child.entityKey}
                                onClick={() => openOrder(child.entityKey, child.customerId)}
                                className="cursor-pointer bg-[#F8FAFD]/70 dark:bg-[#131314]/50 hover:bg-[#EDF2FA] dark:hover:bg-[#282A2C]/80 transition"
                              >
                                <td className="py-2.5 pl-14 pr-5 whitespace-nowrap">
                                  <div className="flex items-center gap-2">
                                    <span className="w-1.5 h-1.5 rounded-full bg-[#9AA0A6]/60" />
                                    <span className="rounded-full bg-[#F3E8FD] dark:bg-[#2D1B3E] px-2 py-0.5 font-mono text-[10px] font-semibold text-[#7627BB] dark:text-[#D7AEFB]">
                                      Line {linePart}
                                    </span>
                                  </div>
                                </td>
                                <td className="py-2.5 px-4">
                                  <div className="font-medium text-[#1F1F1F] dark:text-[#E3E3E3]">
                                    {friendlyEntityTitle(child)}
                                  </div>
                                  {child.matchedMilestone && (() => {
                                    const cm = child.matchedMilestone;
                                    const cmMeta = matchedMilestoneStatusMeta(cm);
                                    return (
                                      <div className="mt-1 flex flex-wrap items-center gap-1.5">
                                        <span
                                          className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[10px] font-medium ${cmMeta.pillClass}`}
                                          title={`Matched milestone: ${cm.displayName || cm.templateId} (${cm.templateId})`}
                                        >
                                          <Flag className="w-2.5 h-2.5 shrink-0 opacity-80" />
                                          <span className="font-semibold">
                                            {cm.displayName || prettifyName(cm.templateId)}
                                          </span>
                                          <span className="opacity-50">·</span>
                                          <span>{cmMeta.label}</span>
                                        </span>
                                        {cm.lastErrorCode && (
                                          <span className="inline-flex items-center rounded-full bg-[#FCE8E6] dark:bg-[#3C1919] px-1.5 py-0.5 font-mono text-[10px] font-semibold text-[#C5221F] dark:text-[#F28B82]">
                                            {cm.lastErrorCode}
                                          </span>
                                        )}
                                      </div>
                                    );
                                  })()}
                                </td>
                                <td className="py-2.5 px-4 text-[11px] font-mono text-[#5F6368] dark:text-[#9AA0A6]">
                                  {child.customerId || '—'}
                                </td>
                                <td className="py-2.5 px-4 whitespace-nowrap">
                                  <span
                                    className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[10px] font-semibold ${childStatus.badgeClass}`}
                                  >
                                    <span
                                      className={`w-1.5 h-1.5 rounded-full ${childStatus.dotClass}`}
                                    />
                                    {childStatus.label}
                                  </span>
                                  {childStatus.fallout && <FalloutBadge small />}
                                </td>
                                <td className="py-2.5 px-4 whitespace-nowrap font-mono text-[11px] tabular-nums text-[#5F6368] dark:text-[#9AA0A6]">
                                  {child.createdAt ? formatShortTime(child.createdAt) : '—'}
                                </td>
                                <td className="py-2.5 px-4 whitespace-nowrap font-mono text-[11px] tabular-nums text-[#5F6368] dark:text-[#9AA0A6]">
                                  {childEta}
                                </td>
                                <td className="py-2.5 px-5 text-right whitespace-nowrap">
                                  <span className="text-xs font-medium text-[#1A73E8] dark:text-[#8AB4F8]">
                                    Track →
                                  </span>
                                </td>
                              </tr>
                            );
                          })}
                      </React.Fragment>
                    );
                  })
                )}
              </tbody>
            </table>
            </div>
          </RefreshingOverlay>

          {/* Clean Table Footer */}
          <div className="px-5 py-3 rounded-b-[24px] border-t border-[#E0E6F0]/80 dark:border-[#333639] bg-[#F8FAFD]/50 dark:bg-[#131314]/30 flex flex-wrap items-center justify-between gap-2 text-xs text-[#5F6368] dark:text-[#9AA0A6]">
            <div className="flex flex-wrap items-center gap-2.5">
              <span className="tabular-nums">
                Showing <strong className="text-[#1F1F1F] dark:text-white">{queueItems.length}</strong>{' '}
                of <strong className="text-[#1F1F1F] dark:text-white">{queueTotalCount}</strong>{' '}
                matching orders
              </span>
              {queueQueryMs !== null && (
                <span
                  className="inline-flex items-center gap-1.5 rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2.5 py-0.5 font-mono text-[11px] tabular-nums text-[#5F6368] dark:text-[#9AA0A6]"
                  title="Server query latency"
                >
                  <span className="w-1.5 h-1.5 rounded-full bg-[#1E8E3E]" />
                  {queueQueryMs}ms
                </span>
              )}
            </div>
            {groupedOrders.length > 0 && groupedOrders.length !== queueItems.length && (
              <span className="tabular-nums text-[11px]">
                Grouped into {groupedOrders.length} root{' '}
                {groupedOrders.length === 1 ? 'order' : 'orders'}
              </span>
            )}
          </div>
        </div>
      </div>
    );
  }

  // =========================================================================
  // MODE 2: FULL-WIDTH TABBED ORDER DETAIL PAGE (selectedEntityKey !== null)
  // =========================================================================
  const activeKeyForBreadcrumb = entity?.entityKey ?? selectedEntityKey;
  const hasLineInKey = activeKeyForBreadcrumb.includes(':');
  const rootOrderNum = hasLineInKey
    ? activeKeyForBreadcrumb.split(':')[0]
    : activeKeyForBreadcrumb;
  const lineItemId = hasLineInKey ? activeKeyForBreadcrumb.split(':')[1] : null;
  const isLineItemView =
    (entity?.entityLevel || '').toUpperCase() === 'ORDER_ITEM' || hasLineInKey;
  const acctOrderCount = customerOrders?.totalOrders ?? 0;

  return (
    <div className="space-y-5">
      {/* 1. Crisp Breadcrumb & Utility Bar (single quiet top row) */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex flex-wrap items-center gap-2.5 min-w-0">
          <button
            type="button"
            onClick={() => {
              if (returnTo) {
                backToOrders();
                returnTo.onReturn();
              } else {
                backToOrders();
              }
            }}
            className="inline-flex items-center gap-1.5 rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] hover:bg-[#D3E3FD] dark:hover:bg-[#004A77] px-3.5 py-1.5 text-xs font-semibold text-[#1F1F1F] dark:text-[#E3E3E3] hover:text-[#041E49] dark:hover:text-[#C2E7FF] transition"
          >
            <ArrowLeft className="w-3.5 h-3.5" />
            {returnTo ? returnTo.label : 'Back to Orders'}
          </button>

          <nav
            aria-label="Order breadcrumb"
            className="flex items-center gap-1.5 text-xs text-[#5F6368] dark:text-[#9AA0A6] truncate"
          >
            <button
              type="button"
              onClick={backToOrders}
              className="hover:text-[#1F1F1F] dark:hover:text-white transition"
            >
              Orders
            </button>
            <span>/</span>
            {lineItemId ? (
              <button
                type="button"
                onClick={() => openOrder(rootOrderNum, entity?.customerId)}
                className="font-mono font-medium text-[#1A73E8] dark:text-[#8AB4F8] hover:underline transition"
                title={`View full Sales Order #${rootOrderNum}`}
              >
                Order #{rootOrderNum}
              </button>
            ) : (
              <span className="font-mono font-medium text-[#1F1F1F] dark:text-white">
                Order #{rootOrderNum}
              </span>
            )}
            {lineItemId && (
              <>
                <span>/</span>
                <span className="font-mono text-[#7627BB] dark:text-[#D7AEFB]">
                  Line {lineItemId}
                </span>
              </>
            )}
          </nav>
        </div>

        <div className="flex items-center gap-2">
          {(timelineLoading || !isTimelineSynced) && entity && (
            <span className="inline-flex items-center gap-1.5 rounded-full bg-[#E8F0FE] dark:bg-[#004A77]/60 px-2.5 py-1 text-[11px] font-medium text-[#1967D2] dark:text-[#C2E7FF]">
              <RefreshCw className="w-3 h-3 animate-spin" />
              Syncing milestones...
            </span>
          )}

          {sseState === 'LIVE' && (
            <span className="inline-flex items-center gap-1.5 rounded-full bg-[#E6F4EA] dark:bg-[#132E1C] px-2.5 py-1 text-[11px] font-medium text-[#137333] dark:text-[#81C995]">
              <span className="w-1.5 h-1.5 rounded-full bg-[#1E8E3E] animate-pulse" />
              Live
            </span>
          )}

          {entity && (
            <button
              type="button"
              onClick={() => copyWithFeedback('summary', buildSupportSummary())}
              className="inline-flex items-center gap-1.5 rounded-full border border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C] px-3.5 py-1.5 text-xs font-medium text-[#1F1F1F] dark:text-[#E3E3E3] transition"
            >
              {copiedAction === 'summary' ? (
                <ClipboardCheck className="w-3.5 h-3.5 text-[#1E8E3E]" />
              ) : (
                <Copy className="w-3.5 h-3.5 text-[#5F6368] dark:text-[#9AA0A6]" />
              )}
              {copiedAction === 'summary' ? 'Copied Summary' : 'Copy Summary'}
            </button>
          )}

          {entity && (
            <div ref={overflowMenuRef} className="relative">
              <button
                type="button"
                onClick={() => setOverflowMenuOpen((v) => !v)}
                className="w-8 h-8 rounded-full border border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C] flex items-center justify-center text-[#444746] dark:text-[#C4C7C5] transition"
                aria-label="More order actions"
                title="More actions"
              >
                <MoreHorizontal className="w-4 h-4" />
              </button>

              {overflowMenuOpen && (
                <div className="absolute right-0 mt-1.5 w-60 rounded-2xl border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] shadow-lg py-1.5 z-40">
                  <button
                    type="button"
                    onClick={() => {
                      copyWithFeedback('id', rootOrderNum);
                      setOverflowMenuOpen(false);
                    }}
                    className="w-full px-3.5 py-2 text-left text-xs text-[#1F1F1F] dark:text-[#E3E3E3] hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C] flex items-center gap-2.5 transition"
                  >
                    <Copy className="w-3.5 h-3.5 text-[#5F6368]" />
                    <span>Copy Order #{rootOrderNum}</span>
                  </button>

                  <button
                    type="button"
                    onClick={() => {
                      copyWithFeedback(
                        'api',
                        `${window.location.origin}/api/v1/orders/${encodeURIComponent(rootOrderNum)}/status`,
                      );
                      setOverflowMenuOpen(false);
                    }}
                    className="w-full px-3.5 py-2 text-left text-xs text-[#1F1F1F] dark:text-[#E3E3E3] hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C] flex items-center gap-2.5 transition"
                  >
                    <Code2 className="w-3.5 h-3.5 text-[#5F6368]" />
                    <span>
                      {copiedAction === 'api' ? 'Copied API URL!' : 'Copy Status API URL'}
                    </span>
                  </button>

                  {entity.customerId && (
                    <button
                      type="button"
                      onClick={() => {
                        const cid = entity.customerId!;
                        setAccountIdFilter(cid);
                        backToOrders();
                      }}
                      className="w-full px-3.5 py-2 text-left text-xs text-[#1967D2] dark:text-[#8AB4F8] hover:bg-[#E8F0FE]/70 dark:hover:bg-[#004A77]/40 flex items-center gap-2.5 transition"
                    >
                      <User className="w-3.5 h-3.5" />
                      <span className="truncate">Filter Orders to Account #{entity.customerId}</span>
                    </button>
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      </div>

      {timelineError && (
        <div className="rounded-2xl border border-[#F28B82]/40 bg-[#FCE8E6] dark:bg-[#3C1919] px-4 py-3 text-xs text-[#C5221F] dark:text-[#F28B82]">
          {timelineError}
        </div>
      )}

      {timelineLoading && !entity ? (
        <div className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-16 text-center text-sm text-[#5F6368] dark:text-[#9AA0A6]">
          Loading order details...
        </div>
      ) : !entity ? (
        <div className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-16 text-center space-y-3">
          <div className="text-sm text-[#5F6368] dark:text-[#9AA0A6]">
            Unable to load details for <span className="font-mono">{selectedEntityKey}</span>.
          </div>
          <button
            type="button"
            onClick={backToOrders}
            className="inline-flex items-center gap-1.5 rounded-full bg-[#D3E3FD] dark:bg-[#004A77] px-4 py-1.5 text-xs font-semibold text-[#041E49] dark:text-[#C2E7FF]"
          >
            <ArrowLeft className="w-3.5 h-3.5" />
            Return to Orders
          </button>
        </div>
      ) : (
        <>
          {/* 2. Spacious, Calm Order Hero Card */}
          <div className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-6 shadow-[0_1px_3px_rgba(16,24,40,0.05)]">
            <div className="flex flex-wrap items-start justify-between gap-6">
              <div className="space-y-3 flex-1 min-w-0">
                {/* Identity Row: Status + Order # + Line + Clickable Account Pill */}
                <div className="flex flex-wrap items-center gap-2">
                  {heroStatus && (
                    <>
                      <span
                        className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-0.5 text-xs font-semibold ${heroStatus.badgeClass}`}
                      >
                        <span className={`w-2 h-2 rounded-full ${heroStatus.dotClass}`} />
                        {heroStatus.label}
                      </span>
                      {heroStatus.fallout && <FalloutBadge />}
                    </>
                  )}

                  <button
                    type="button"
                    onClick={() => copyWithFeedback('id', rootOrderNum)}
                    className="inline-flex items-center gap-1.5 rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] hover:bg-[#E2E9F4] dark:hover:bg-[#333639] px-3 py-0.5 text-xs font-mono font-semibold text-[#1F1F1F] dark:text-white transition"
                    title="Copy Order Number"
                  >
                    <span className="font-sans text-[10px] font-medium uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
                      Order #
                    </span>
                    {rootOrderNum}
                    {copiedAction === 'id' ? (
                      <Check className="w-3 h-3 text-[#1E8E3E]" />
                    ) : (
                      <Copy className="w-3 h-3 opacity-60" />
                    )}
                  </button>

                  {lineItemId && (
                    <span className="inline-flex items-center rounded-full bg-[#F3E8FD] dark:bg-[#2D1B3E] px-2.5 py-0.5 text-[11px] font-mono font-semibold text-[#7627BB] dark:text-[#D7AEFB]">
                      Line {lineItemId}
                    </span>
                  )}

                  {entity.customerId && (
                    <button
                      type="button"
                      onClick={() => setDetailTab('account')}
                      className="inline-flex items-center gap-1.5 rounded-full border border-[#C2E7FF] dark:border-[#004A77] bg-[#E8F0FE]/70 dark:bg-[#004A77]/40 hover:bg-[#D3E3FD] dark:hover:bg-[#004A77]/70 px-3 py-0.5 text-xs font-medium text-[#041E49] dark:text-[#C2E7FF] transition"
                      title="Open Account Orders tab"
                    >
                      <User className="w-3.5 h-3.5 text-[#1A73E8] dark:text-[#8AB4F8]" />
                      <span>Account:</span>
                      <span className="font-mono font-semibold">{entity.customerId}</span>
                      {acctOrderCount > 0 && (
                        <span className="rounded-full bg-white/90 dark:bg-[#1E1F20] px-1.5 py-0 text-[10px] font-semibold text-[#1967D2] dark:text-[#8AB4F8]">
                          {acctOrderCount} {acctOrderCount === 1 ? 'order' : 'orders'}
                        </span>
                      )}
                    </button>
                  )}
                </div>

                {/* Order Title */}
                <h1 className="font-display text-2xl font-bold tracking-tight text-[#1F1F1F] dark:text-white">
                  {friendlyEntityTitle(entity)}
                </h1>

                {/* 1-Line Plain-English Progress Headline */}
                <p className="text-sm text-[#444746] dark:text-[#C4C7C5]">
                  {!isTimelineSynced && timelineLoading ? (
                    <span className="text-[#5F6368] dark:text-[#9AA0A6]">
                      Syncing latest milestones and SLA clocks...
                    </span>
                  ) : entity.status === 'COMPLETED' ? (
                    stages.every((s) => s.status === 'COMPLETED') ? (
                      <>All {stages.length} milestones completed.</>
                    ) : (
                      <>
                        Completed. {stages.filter((s) => s.status === 'COMPLETED').length} of {stages.length} milestones done;
                        the rest never started.
                      </>
                    )
                  ) : currentStageIndex >= 0 && stages[currentStageIndex] ? (
                    <>
                      <strong className="text-[#1F1F1F] dark:text-white">
                        Step {currentStageIndex + 1} of {stages.length}:
                      </strong>{' '}
                      {stages[currentStageIndex].milestone?.startedAt ? 'Currently on' : 'Next:'}{' '}
                      <span className="font-semibold text-[#1F1F1F] dark:text-white">
                        {stages[currentStageIndex].title}
                      </span>
                      {activeFallouts.length === 0 && heroFalloutItems > 0 && (
                        <span className="text-[#C5221F] dark:text-[#F28B82] font-medium" data-testid="header-fallout">
                          {' '}
                          · {heroFalloutItems} {heroFalloutItems === 1 ? 'item' : 'items'} in fallout
                        </span>
                      )}
                      {activeFallouts.length > 0 && (
                        // 004/FR-048: the failed task may be any task in the workflow, tracked or not
                        <span className="text-[#C5221F] dark:text-[#F28B82] font-medium" data-testid="header-fallout">
                          {' '}
                          · Fallout in {activeFallouts[0].failedActivityId || activeFallouts[0].templateId || 'a task'}
                          {activeFallouts[0].errorCode ? ` · ${activeFallouts[0].errorCode}` : ''}
                          {activeFallouts[0].assignedGroup ? ` · with ${prettifyName(activeFallouts[0].assignedGroup)}` : ''}
                          {activeFallouts.length > 1 ? ` (+${activeFallouts.length - 1} more)` : ''}
                        </span>
                      )}
                    </>
                  ) : (
                    <>Order tracking initialized.</>
                  )}
                </p>

                {/* Smart Multi-Item Rollup Pill Bar: the order's own page only (an item page has the item switcher) */}
                {childItemOverviews.length > 0 && entity.entityLevel !== 'ORDER_ITEM' && (
                  <div className="flex flex-wrap items-center gap-2 pt-0.5">
                    <span className="inline-flex items-center gap-1.5 rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-3 py-1 text-xs font-semibold text-[#1F1F1F] dark:text-white tabular-nums">
                      <Package className="w-3.5 h-3.5 text-[#1A73E8] dark:text-[#8AB4F8]" />
                      {itemRollup.totalItems} {itemRollup.totalItems === 1 ? 'Item' : 'Items'}
                    </span>

                    {(['COMPLETED', 'ON_TRACK', 'AT_RISK', 'BREACHED', 'NOT_STARTED'] as Health[])
                      .filter((h) => itemRollup.byHealth[h] > 0)
                      .map((h) => (
                        <span
                          key={h}
                          className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs font-semibold tabular-nums ${HEALTH_META[h].pillClass}`}
                        >
                          <span className={`w-1.5 h-1.5 rounded-full ${HEALTH_META[h].dotClass}`} />
                          {itemRollup.byHealth[h]} {HEALTH_META[h].label}
                        </span>
                      ))}
                    {itemRollup.falloutItems > 0 && (
                      <span className={`inline-flex items-center rounded-full border px-3 py-1 text-xs font-semibold tabular-nums ${FALLOUT_BADGE.pillClass}`}>
                        {itemRollup.falloutItems} in fallout
                      </span>
                    )}

                    {(itemRollup.shipToHomeCount > 0 ||
                      itemRollup.inStorePickupCount > 0 ||
                      itemRollup.digitalCount > 0) && (
                      <span className="text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6] pl-1">
                        {[
                          itemRollup.shipToHomeCount > 0
                            ? `${itemRollup.shipToHomeCount} Ship to Home`
                            : null,
                          itemRollup.inStorePickupCount > 0
                            ? `${itemRollup.inStorePickupCount} In-Store Pickup`
                            : null,
                          itemRollup.digitalCount > 0
                            ? `${itemRollup.digitalCount} Digital`
                            : null,
                        ]
                          .filter(Boolean)
                          .join(' · ')}
                      </span>
                    )}
                  </div>
                )}

                {/* Inline Order Facts Row (only populated fields) */}
                <div className="flex flex-wrap items-center gap-x-5 gap-y-1.5 pt-1 text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                  {entity.orderType && (
                    <span>
                      Order Type:{' '}
                      <strong className="text-[#1F1F1F] dark:text-[#E3E3E3] font-mono">
                        {entity.orderType}
                      </strong>
                    </span>
                  )}
                  {entity.createdAt && (
                    <span>
                      Placed:{' '}
                      <strong className="text-[#1F1F1F] dark:text-[#E3E3E3] tabular-nums">
                        {formatShortTime(entity.createdAt)}
                      </strong>
                    </span>
                  )}
                  {entity.channel && (
                    <span>
                      Channel:{' '}
                      <strong className="text-[#1F1F1F] dark:text-[#E3E3E3]">
                        {prettifyName(entity.channel)}
                      </strong>
                    </span>
                  )}
                  {entity.accountType && (
                    <span>
                      Tier:{' '}
                      <strong className="text-[#1F1F1F] dark:text-[#E3E3E3]">
                        {entity.accountType}
                      </strong>
                    </span>
                  )}
                  {entity.subscriberId && (
                    <span>
                      Subscriber:{' '}
                      <strong className="text-[#1F1F1F] dark:text-[#E3E3E3] font-mono">
                        {entity.subscriberId}
                      </strong>
                    </span>
                  )}
                </div>
              </div>

              {/* Right Calm ETA / Completed Card + 1-Click Copy Customer Update */}
              <div className="flex flex-col items-stretch gap-2.5 min-w-[230px] shrink-0">
                <div className="p-4 rounded-2xl bg-[#F8FAFD] dark:bg-[#131314] border border-[#E0E6F0]/80 dark:border-[#333639]">
                  <div className="text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6]">
                    {entity.status === 'COMPLETED' ? 'Completed At' : 'Estimated Completion'}
                  </div>
                  <div className="mt-1 flex items-center gap-2 font-display text-base font-bold tabular-nums text-[#1F1F1F] dark:text-white">
                    <Clock className="w-4 h-4 text-[#1A73E8] dark:text-[#8AB4F8] shrink-0" />
                    {entity.closedAt
                      ? formatShortTime(entity.closedAt)
                      : entity.predictedP50At
                        ? formatShortTime(entity.predictedP50At)
                        : 'Calculating...'}
                  </div>
                  {entity.lastEventTime && (
                    <div className="mt-1.5 text-[11px] text-[#5F6368] dark:text-[#9AA0A6] tabular-nums">
                      Updated {formatShortTime(entity.lastEventTime)}
                    </div>
                  )}
                </div>

                {childItemOverviews.length > 0 && (
                  <button
                    type="button"
                    onClick={() => copyWithFeedback('customerUpdate', buildCustomerUpdate())}
                    className="inline-flex items-center justify-center gap-2 rounded-full bg-[#D3E3FD] dark:bg-[#004A77] hover:bg-[#C2E7FF] dark:hover:bg-[#005B91] px-4 py-2 text-xs font-semibold text-[#041E49] dark:text-[#C2E7FF] transition shadow-sm"
                    title="Copy a plain-English customer update grouped by Ship to Home & In-Store Pickup"
                  >
                    {copiedAction === 'customerUpdate' ? (
                      <>
                        <ClipboardCheck className="w-3.5 h-3.5 text-[#137333] dark:text-[#81C995]" />
                        <span>Copied Customer Update</span>
                      </>
                    ) : (
                      <>
                        <Copy className="w-3.5 h-3.5" />
                        <span>Copy Customer Update</span>
                      </>
                    )}
                  </button>
                )}
              </div>
            </div>
          </div>

          {/* 3. 4 Clean Horizontal Tabs Inside the Order Page */}
          <div className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] shadow-[0_1px_2px_rgba(16,24,40,0.04)] overflow-hidden">
            {/* Horizontal Tab Bar */}
            <div className="px-6 border-b border-[#E0E6F0] dark:border-[#333639] flex items-center gap-1 overflow-x-auto">
              {(
                [
                  {
                    id: 'progress' as const,
                    label: 'Progress',
                    count: null,
                  },
                  {
                    id: 'linked' as const,
                    label: 'Linked Orders',
                    count: scopedOrderEntities.length,
                  },
                  {
                    id: 'account' as const,
                    label: 'Account Orders',
                    count: entity.customerId ? acctOrderCount : null,
                  },
                  ...(hasFeature('replay')
                    ? [{ id: 'why' as const, label: 'Timeline & why', count: null }]
                    : []),
                  {
                    id: 'audit' as const,
                    label: 'Technical Audit',
                    count: null,
                  },
                ]
              ).map((tab) => {
                const active = detailTab === tab.id;
                return (
                  <button
                    key={tab.id}
                    type="button"
                    onClick={() => setDetailTab(tab.id)}
                    className={`relative px-4 py-3.5 text-xs font-semibold whitespace-nowrap transition flex items-center gap-2 ${
                      active
                        ? 'text-[#1A73E8] dark:text-[#8AB4F8]'
                        : 'text-[#5F6368] dark:text-[#9AA0A6] hover:text-[#1F1F1F] dark:hover:text-white'
                    }`}
                  >
                    <span>{tab.label}</span>
                    {tab.count !== null && (
                      <span
                        className={`rounded-full px-2 py-0.5 text-[10px] font-semibold tabular-nums ${
                          active
                            ? 'bg-[#D3E3FD] dark:bg-[#004A77] text-[#041E49] dark:text-[#C2E7FF]'
                            : 'bg-[#F0F4F9] dark:bg-[#282A2C] text-[#5F6368] dark:text-[#9AA0A6]'
                        }`}
                      >
                        {tab.count}
                      </span>
                    )}
                    {active && (
                      <span className="absolute bottom-0 left-3 right-3 h-[3px] rounded-t-full bg-[#1A73E8] dark:bg-[#8AB4F8]" />
                    )}
                  </button>
                );
              })}
            </div>

            {/* TAB 1: PROGRESS (Default) */}
            {detailTab === 'progress' && (
              <div className="p-6 space-y-6">
                {focusFalloutId && (
                  <FalloutFocusCard
                    falloutId={focusFalloutId}
                    canMove={canMoveFallouts}
                    onDismiss={() => setFocusFalloutId(null)}
                    onShowHistory={() =>
                      document.getElementById('fallout-history')?.scrollIntoView({ behavior: 'smooth', block: 'start' })
                    }
                  />
                )}
                {/* Customer journey: order + items + companion orders, journey SLA vs own SLAs */}
                {selectedEntityKey && (
                  <CustomerJourneyPanel
                    entityKey={selectedEntityKey}
                    onOpenEntity={(key) => openOrder(key)}
                  />
                )}
                {/* Compact Order Items Switcher Bar (when viewing a specific Line Item) */}
                {isLineItemView && childItemOverviews.length > 0 && (
                  <div className="rounded-2xl bg-[#F8FAFD] dark:bg-[#131314] border border-[#E0E6F0] dark:border-[#333639] p-4 space-y-3">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex items-center gap-2">
                        <Package className="w-4 h-4 text-[#1A73E8] dark:text-[#8AB4F8]" />
                        <span className="font-display text-xs font-bold text-[#1F1F1F] dark:text-white">
                          Order #{rootOrderNum} Items ({childItemOverviews.length})
                        </span>
                        <span className="text-[11px] text-[#5F6368] dark:text-[#9AA0A6]">
                          Switch line items in 1 click
                        </span>
                      </div>

                      <button
                        type="button"
                        onClick={() => openOrder(rootOrderNum, entity.customerId)}
                        className="inline-flex items-center gap-1.5 rounded-full bg-white dark:bg-[#1E1F20] border border-[#DDE3EA] dark:border-[#333639] hover:bg-[#E8F0FE] dark:hover:bg-[#004A77]/60 hover:border-[#1A73E8]/40 px-3 py-1 text-[11px] font-semibold text-[#1967D2] dark:text-[#8AB4F8] transition"
                      >
                        <Layers className="w-3.5 h-3.5" />
                        View Full Sales Order Overview
                      </button>
                    </div>

                    <div className="space-y-2">
                      {groupedChildItems.map((grp) => {
                        const GroupIcon =
                          grp.key === 'SHIP_TO_HOME'
                            ? Truck
                            : grp.key === 'IN_STORE_PICKUP'
                              ? Store
                              : Zap;
                        return (
                          <div
                            key={grp.key}
                            className="flex flex-wrap items-center gap-2"
                          >
                            <span className="inline-flex items-center gap-1 text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6] min-w-[116px]">
                              <GroupIcon className="w-3 h-3 opacity-80" />
                              {grp.title}
                            </span>

                            <div className="flex flex-wrap items-center gap-1.5 flex-1">
                              {grp.items.map((item) => {
                                const isActiveItem = item.entityKey === entity.entityKey;
                                const linePart = item.entityKey.includes(':')
                                  ? item.entityKey.split(':')[1]
                                  : item.entityKey;
                                const st = humanStatusLabel(item.status, item.hasActiveFallout, item.health);
                                const issueTrack = item.tracks.find(
                                  (t) => trackStatusStyle(t.status).isIssue,
                                );
                                const hasIssue =
                                  isItemNeedingAttention(item.status, item.hasActiveFallout) ||
                                  Boolean(issueTrack);
                                // 005/FR-082: red only for a fallout or a breach; at risk is amber (the dot is the health)
                                const chipRed = st.fallout || entityHealth(item) === 'BREACHED';
                                const chipAmber = !chipRed && entityHealth(item) === 'AT_RISK';

                                return (
                                  <button
                                    key={item.entityKey}
                                    type="button"
                                    onClick={() => openOrder(item.entityKey, entity.customerId)}
                                    className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs transition ${
                                      isActiveItem
                                        ? 'border-[#1A73E8] bg-[#D3E3FD] dark:bg-[#004A77] text-[#041E49] dark:text-[#C2E7FF] font-semibold ring-2 ring-[#1A73E8]/20'
                                        : chipRed
                                          ? 'border-[#D93025]/35 bg-[#FCE8E6]/55 dark:bg-[#3C1919]/50 text-[#1F1F1F] dark:text-[#E3E3E3] hover:border-[#D93025]/60'
                                          : chipAmber
                                            ? 'border-[#F9AB00]/40 bg-[#FEF7E0]/60 dark:bg-[#332609]/50 text-[#1F1F1F] dark:text-[#E3E3E3] hover:border-[#F9AB00]/70'
                                            : 'border-[#DDE3EA] dark:border-[#333639] bg-white dark:bg-[#1E1F20] text-[#444746] dark:text-[#C4C7C5] hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C]'
                                    }`}
                                    title={`${item.displayTitle || prettifyName(item.itemType)} (${linePart}) — ${st.label}${
                                      issueTrack
                                        ? ` · ${issueTrack.label}: ${issueTrack.lastErrorCode || issueTrack.status}`
                                        : ''
                                    }`}
                                  >
                                    <span className={`w-2 h-2 rounded-full shrink-0 ${st.dotClass}`} />
                                    <span className="font-mono text-[10px] font-semibold opacity-80">
                                      {linePart}
                                    </span>
                                    <span className="truncate max-w-[140px]">
                                      {item.displayTitle || prettifyName(item.itemType)}
                                    </span>
                                    {st.fallout ? (
                                      <FalloutBadge small />
                                    ) : hasIssue ? (
                                      <span className={`inline-flex items-center gap-0.5 rounded-full px-1.5 py-0 text-[10px] font-semibold ${
                                        chipAmber ? 'bg-[#FEF7E0] dark:bg-[#332609] text-[#B06000] dark:text-[#FDD663]' : 'bg-[#FCE8E6] dark:bg-[#3C1919] text-[#C5221F] dark:text-[#F28B82]'
                                      }`}>
                                        <AlertTriangle className="w-2.5 h-2.5" />
                                        {st.label}
                                      </span>
                                    ) : null}
                                  </button>
                                );
                              })}
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  </div>
                )}

                {/* Shared Order Gates header when viewing Root Sales Order with multiple line items */}
                {!isLineItemView && childItemOverviews.length > 0 && (
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div>
                      <h2 className="font-display text-sm font-bold text-[#1F1F1F] dark:text-white">
                        Shared Order Gates
                      </h2>
                      <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                        Order-wide validation gates completed before individual item fulfillment, provisioning, and billing.
                      </p>
                    </div>
                    {stages.length > 0 && (
                      <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-3 py-1 text-[11px] font-semibold text-[#444746] dark:text-[#C4C7C5] tabular-nums">
                        {completedCount} of {stages.length} gates complete
                      </span>
                    )}
                  </div>
                )}

                {/* Compact, Scalable M3 Milestone Progress Rail & Step Chips (scales cleanly from 3 to 12+ steps) */}
                {!isTimelineSynced && timelineLoading ? (
                  <div className="rounded-2xl bg-[#F8FAFD] dark:bg-[#131314] border border-[#E0E6F0]/80 dark:border-[#333639] p-4 space-y-3 animate-pulse">
                    <div className="flex items-center justify-between">
                      <div className="h-3 w-36 rounded-full bg-[#E0E6F0] dark:bg-[#282A2C]" />
                      <div className="h-3 w-20 rounded-full bg-[#E0E6F0] dark:bg-[#282A2C]" />
                    </div>
                    <div className="h-2 w-full rounded-full bg-[#E0E6F0] dark:bg-[#282A2C]" />
                    <div className="grid grid-cols-2 sm:grid-cols-4 gap-2">
                      {[1, 2, 3, 4].map((n) => (
                        <div
                          key={n}
                          className="h-12 rounded-xl bg-[#E0E6F0]/70 dark:bg-[#282A2C]"
                        />
                      ))}
                    </div>
                  </div>
                ) : stages.length === 0 ? (
                  <div className="py-8 text-center text-sm text-[#5F6368] dark:text-[#9AA0A6]">
                    Waiting for first milestone event...
                  </div>
                ) : (
                  <div className="space-y-3">
                    {/* 1. Sleek Segmented Linear Progress Bar + Optional Phase Filter Pills */}
                    <div className="space-y-2">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex flex-wrap items-center gap-2 text-xs">
                          <span className="font-semibold text-[#1F1F1F] dark:text-white tabular-nums">
                            {completedCount} of {stages.length} complete
                          </span>
                          <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2 py-0.5 text-[11px] font-mono font-semibold text-[#5F6368] dark:text-[#9AA0A6] tabular-nums">
                            {progressPct}%
                          </span>
                        </div>

                        {distinctStagePhases.length > 1 && (
                          <div className="flex flex-wrap items-center gap-1">
                            <button
                              type="button"
                              onClick={() => setStagePhaseFilter('ALL')}
                              className={`rounded-full px-2.5 py-0.5 text-[11px] font-semibold transition ${
                                stagePhaseFilter === 'ALL'
                                  ? 'bg-[#D3E3FD] dark:bg-[#004A77] text-[#041E49] dark:text-[#C2E7FF]'
                                  : 'bg-[#F0F4F9] dark:bg-[#282A2C] text-[#5F6368] dark:text-[#9AA0A6] hover:text-[#1F1F1F] dark:hover:text-white'
                              }`}
                            >
                              All ({stages.length})
                            </button>
                            {distinctStagePhases.map((phaseKey) => (
                              <button
                                key={phaseKey}
                                type="button"
                                onClick={() => setStagePhaseFilter(phaseKey)}
                                className={`rounded-full px-2.5 py-0.5 text-[11px] font-semibold transition ${
                                  stagePhaseFilter === phaseKey
                                    ? 'bg-[#D3E3FD] dark:bg-[#004A77] text-[#041E49] dark:text-[#C2E7FF]'
                                    : 'bg-[#F0F4F9] dark:bg-[#282A2C] text-[#5F6368] dark:text-[#9AA0A6] hover:text-[#1F1F1F] dark:hover:text-white'
                                }`}
                              >
                                {phaseKey} ({stagePhaseCounts[phaseKey]})
                              </button>
                            ))}
                          </div>
                        )}
                      </div>

                      {/* Segmented Pill Rail — always 1 compact horizontal line regardless of 3 or 12+ milestones */}
                      <div className="flex items-center gap-1" role="list" aria-label="Milestone progress">
                        {stages.map((st, idx) => {
                          const isSelected = inspectedStage?.stepNumber === st.stepNumber;
                          const segColor =
                            st.status === 'COMPLETED'
                              ? 'bg-[#1E8E3E]'
                              : st.status === 'IN_FALLOUT' || st.status === 'BREACHED'
                                ? 'bg-[#D93025]'
                                : st.status === 'JEOPARDY' || st.status === 'WARNING'
                                  ? 'bg-[#F9AB00]'
                                  : st.status === 'PAUSED'
                                    ? 'bg-[#9334E6]'
                                    : st.status === 'IN_PROGRESS'
                                      ? 'bg-[#1A73E8]'
                                      : 'bg-[#E2E8F0] dark:bg-[#2F3236]';
                          const dimmed =
                            stagePhaseFilter !== 'ALL' &&
                            classifyMilestonePhase(st.templateId, st.title).label !==
                              stagePhaseFilter;
                          return (
                            <button
                              key={`seg-${st.templateId}-${st.stepNumber}`}
                              type="button"
                              onClick={() => setSelectedStageIndex(idx)}
                              title={`Step ${st.stepNumber}: ${st.title} (${prettifyName(st.status)})`}
                              className={`h-2 flex-1 rounded-full transition-all ${segColor} ${
                                isSelected
                                  ? 'ring-2 ring-offset-1 ring-[#1A73E8]/60 dark:ring-offset-[#1E1F20] scale-y-125'
                                  : 'hover:opacity-85'
                              } ${dimmed ? 'opacity-25' : ''}`}
                            />
                          );
                        })}
                      </div>
                    </div>

                    {/* 2. Compact Wrapping Milestone Chips (never squishes even with 6–12+ milestones) */}
                    <div
                      className={`grid gap-2 ${
                        visibleStages.length <= 2
                          ? 'grid-cols-1 sm:grid-cols-2'
                          : visibleStages.length === 3
                            ? 'grid-cols-1 sm:grid-cols-3'
                            : 'grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4'
                      }`}
                    >
                      {visibleStages.map(({ st, idx, phase }) => {
                        const isSelected = inspectedStage?.stepNumber === st.stepNumber;
                        // 005/FR-082: the step's health (four states + not started); a fallout is a badge beside it
                        const h = milestoneHealth(st.milestone ?? { status: st.status });
                        const isDone = h === 'COMPLETED';
                        // 004/FR-048: the engine places a fallout on the step being waited on (its milestoneId); a
                        // fallout without one falls back to its own task's step
                        const openFallout = activeFallouts.find((f) =>
                          f.milestoneId ? f.milestoneId === st.milestone?.milestoneId : Boolean(f.templateId) && f.templateId === st.templateId,
                        );
                        const isBlocked = Boolean(openFallout) || st.status === 'IN_FALLOUT';
                        // nothing is "next" once the order or item is closed
                        const isNext = !isDone && idx === firstOpenStageIndex && entity.status !== 'COMPLETED' && entity.status !== 'CANCELLED';
                        const isWarn = h === 'AT_RISK';
                        const isBreached = h === 'BREACHED';
                        const isActive = h === 'ON_TRACK';
                        const isPaused = st.status === 'PAUSED';

                        const circleClasses = isDone
                          ? 'bg-[#1E8E3E] text-white border-[#1E8E3E]'
                          : isBreached
                            ? 'bg-[#D93025] text-white border-[#D93025] ring-2 ring-[#D93025]/25'
                            : isWarn
                              ? 'bg-[#F9AB00] text-white border-[#F9AB00] ring-2 ring-[#F9AB00]/25'
                              : isActive
                                ? 'bg-[#1A73E8] text-white border-[#1A73E8] ring-2 ring-[#1A73E8]/25'
                                : 'bg-white dark:bg-[#1E1F20] text-[#5F6368] dark:text-[#9AA0A6] border-[#D0D7E2] dark:border-[#3C4043]';

                        const overdue = st.milestone?.slaBreachAt ? overdueLabel(st.milestone.slaBreachAt) : '';
                        const statusSubtext = isDone
                          ? st.milestone?.slaOutcome === 'COMPLETED_LATE'
                            ? `Completed · ${formatLateBy(st.milestone.lateByMs)} late`
                            : st.milestone?.startedAt && st.milestone?.completedAt
                              ? `Completed · ${formatElapsedBetween(st.milestone.startedAt, st.milestone.completedAt)}`
                              : 'Completed'
                          : isBreached
                            ? `Breached${overdue ? ` · ${overdue} overdue` : ''}`
                            : isWarn
                              ? 'At risk'
                              : isActive
                                ? isPaused ? 'On track · paused' : 'On track'
                                : h === 'SKIPPED'
                                  ? 'Skipped'
                                  : isNext
                                    ? 'Not started · up next'
                                    : 'Not started';
                        const falloutTask = openFallout?.failedActivityId || openFallout?.templateId || '';
                        const falloutWhy = falloutPlacementText(
                          (openFallout?.details?.placedBy as string | undefined) ?? null,
                          openFallout?.failedActivityId ?? null,
                        );
                        const falloutTitle = isBlocked
                          ? `Fallout${falloutTask ? ` in ${falloutTask}` : ''}${
                              openFallout?.errorCode ? ` · ${openFallout.errorCode}` : st.milestone?.lastErrorCode ? ` · ${st.milestone.lastErrorCode}` : ''
                            }${falloutWhy ? `. ${falloutWhy}` : ''}`
                          : '';

                        return (
                          <button
                            key={`${st.templateId}-${st.stepNumber}`}
                            type="button"
                            onClick={() => setSelectedStageIndex(idx)}
                            title={`Step ${st.stepNumber}: ${st.title} (${phase.label}) — ${statusSubtext}${falloutTitle ? `\n${falloutTitle}` : ''}`}
                            className={`flex items-center gap-2.5 text-left rounded-xl border px-3 py-2 transition min-w-0 ${
                              isSelected
                                ? 'border-[#1A73E8] bg-[#E8F0FE]/70 dark:bg-[#004A77]/35 ring-1 ring-[#1A73E8]/25'
                                : isBlocked
                                  ? 'border-[#D93025]/35 bg-[#FCE8E6]/45 dark:bg-[#3C1919]/35 hover:border-[#D93025]/60'
                                  : 'border-[#E0E6F0] dark:border-[#333639] bg-[#F8FAFD]/70 dark:bg-[#131314]/70 hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C]'
                            }`}
                          >
                            <div
                              className={`w-6 h-6 rounded-full border flex items-center justify-center text-[11px] font-bold shrink-0 ${circleClasses}`}
                            >
                              {isDone ? (
                                <Check className="w-3.5 h-3.5 stroke-[2.5]" />
                              ) : isBreached || isWarn ? (
                                <AlertTriangle className="w-3 h-3" />
                              ) : isPaused ? (
                                <PauseCircle className="w-3 h-3" />
                              ) : (
                                st.stepNumber
                              )}
                            </div>

                            <div className="min-w-0 flex-1">
                              <div className="flex items-center gap-1.5 min-w-0">
                                <span className="text-xs font-semibold text-[#1F1F1F] dark:text-white truncate">
                                  {st.title}
                                </span>
                                {isBlocked && <FalloutBadge small title={falloutTitle} />}
                              </div>
                              <div className="mt-0.5 flex items-center gap-1.5 min-w-0">
                                <span
                                  className={`text-[11px] font-medium truncate ${
                                    isBreached
                                      ? 'text-[#C5221F] dark:text-[#F28B82]'
                                      : isWarn
                                        ? 'text-[#B06000] dark:text-[#FDD663]'
                                        : isActive
                                          ? 'text-[#1967D2] dark:text-[#8AB4F8]'
                                          : isDone
                                            ? 'text-[#137333] dark:text-[#81C995]'
                                            : 'text-[#5F6368] dark:text-[#9AA0A6]'
                                  }`}
                                >
                                  {statusSubtext}
                                </span>
                                {distinctStagePhases.length > 1 && (
                                  <span
                                    className={`shrink-0 rounded-full px-1.5 py-0 text-[9px] font-semibold ${phase.toneClass}`}
                                  >
                                    {phase.label}
                                  </span>
                                )}
                              </div>
                            </div>
                          </button>
                        );
                      })}
                    </div>
                  </div>
                )}

                {/* Selected step details: only when they add something (the step started, or the user picked it), so the
                    current step is not repeated a third time below the headline and the stepper (005/FR-081) */}
                {inspectedStage && (inspectedStage.milestone?.startedAt
                  || (selectedStageIndex !== null && entity.status !== 'COMPLETED' && entity.status !== 'CANCELLED')) && (() => {
                  const inspectedPhase = classifyMilestonePhase(
                    inspectedStage.templateId,
                    inspectedStage.title,
                  );
                  return (
                    <div className="rounded-2xl bg-[#F8FAFD] dark:bg-[#131314] border border-[#E0E6F0]/80 dark:border-[#333639] px-4 py-3.5 flex flex-wrap items-center justify-between gap-4">
                      <div className="space-y-0.5 min-w-0">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="text-[11px] font-medium text-[#5F6368] dark:text-[#9AA0A6]">
                            Step {inspectedStage.stepNumber} of {stages.length}
                          </span>
                          <span
                            className={`inline-flex items-center rounded-full px-2 py-0.5 text-[10px] font-semibold ${inspectedPhase.toneClass}`}
                          >
                            {inspectedPhase.label}
                          </span>
                        </div>
                        <div className="font-display text-sm font-bold text-[#1F1F1F] dark:text-white">
                          {inspectedStage.title}
                        </div>

                      </div>

                      <div className="flex flex-wrap items-center gap-5 text-xs">
                        <div>
                          <div className="text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
                            Started
                          </div>
                          <div className="mt-0.5 font-medium tabular-nums text-[#1F1F1F] dark:text-[#E3E3E3]">
                            {inspectedStage.milestone?.startedAt
                              ? formatShortTime(inspectedStage.milestone.startedAt)
                              : 'Not started'}
                          </div>
                        </div>
                        <div>
                          <div className="text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
                            Completed
                          </div>
                          <div className="mt-0.5 font-medium tabular-nums text-[#1F1F1F] dark:text-[#E3E3E3]">
                            {inspectedStage.milestone?.completedAt
                              ? formatShortTime(inspectedStage.milestone.completedAt)
                              : '—'}
                          </div>
                        </div>
                        {inspectedStage.milestone?.slaBreachAt && (
                          <div>
                            <div className="text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
                              Breach deadline
                            </div>
                            <div className="mt-0.5 font-medium tabular-nums text-[#1F1F1F] dark:text-[#E3E3E3]">
                              {formatShortTime(inspectedStage.milestone.slaBreachAt)}
                              {inspectedStage.milestone.slaOutcome === 'BREACHED_OPEN' && (
                                <span className="ml-1.5 font-semibold text-[#C5221F] dark:text-[#F28B82]">
                                  {overdueLabel(inspectedStage.milestone.slaBreachAt)} overdue
                                </span>
                              )}
                              {inspectedStage.milestone.slaOutcome === 'COMPLETED_LATE' && (
                                <span className="ml-1.5 font-semibold text-[#C5221F] dark:text-[#F28B82]">
                                  done {formatLateBy(inspectedStage.milestone.lateByMs)} late
                                </span>
                              )}
                            </div>
                          </div>
                        )}
                        {inspectedStage.milestone?.hardMaxMs && (
                          <div>
                            <div className="text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
                              SLA Limit
                            </div>
                            <div className="mt-0.5 font-medium tabular-nums text-[#1F1F1F] dark:text-[#E3E3E3]">
                              {formatDurationMs(inspectedStage.milestone.hardMaxMs)}
                            </div>
                          </div>
                        )}
                        {(inspectedStage.milestone?.retryCount ?? 0) > 0 && (
                          <div>
                            <div className="text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
                              Retries
                            </div>
                            <div className="mt-0.5 font-semibold tabular-nums text-[#B06000] dark:text-[#FDD663]">
                              {inspectedStage.milestone?.retryCount}
                            </div>
                          </div>
                        )}
                      </div>
                    </div>
                  );
                })()}

                {/* Active / Resolved Fallout Resolution Cards */}
                {(syncedTimeline?.fallouts ?? []).length > 0 &&
                  (() => {
                    // ADR-014: a domain exception coalesced into a Flowable fallout is the SAME incident, not
                    // a separate resolved episode. Exclude it from episodes/downtime/repeat counting and show it
                    // as a note on the fallout it was merged into.
                    const coalescedTarget = (f: { resolutionAction?: string | null }) => {
                      const ra = (f.resolutionAction || '').trim();
                      return ra.toUpperCase().startsWith('COALESCED_TO_BPMN:') ? ra.slice(ra.indexOf(':') + 1) : null;
                    };
                    const mergedInto = new Map<string, typeof rawFallouts>();
                    const rawFallouts = syncedTimeline?.fallouts ?? [];
                    for (const f of rawFallouts) {
                      const target = coalescedTarget(f);
                      if (target) mergedInto.set(target, [...(mergedInto.get(target) ?? []), f]);
                    }
                    const allFallouts = rawFallouts.filter((f) => !coalescedTarget(f));
                    // Open first, then most recently opened: what needs action is at the top.
                    const orderedEpisodes = [...allFallouts].sort((a, b) => {
                      const aOpen = a.falloutStatus !== 'RESOLVED' && a.falloutStatus !== 'CANCELLED' ? 1 : 0;
                      const bOpen = b.falloutStatus !== 'RESOLVED' && b.falloutStatus !== 'CANCELLED' ? 1 : 0;
                      if (aOpen !== bOpen) return bOpen - aOpen;
                      return (Date.parse(b.openedAt || b.createdAt || '') || 0) - (Date.parse(a.openedAt || a.createdAt || '') || 0);
                    });
                    const chronological = [...allFallouts].sort((a, b) => {
                      const ta = Date.parse(a.openedAt || a.createdAt || '') || 0;
                      const tb = Date.parse(b.openedAt || b.createdAt || '') || 0;
                      return ta - tb;
                    });
                    const groupCounts = new Map<string, { count: number; lastId: string }>();
                    const metaById = new Map<
                      string,
                      { occurrenceCount: number; isRepeat: boolean; previousFalloutId: string | null }
                    >();

                    for (const item of chronological) {
                      const signature = `${(item.errorCode || 'UNKNOWN').toUpperCase()}::${(
                        item.milestoneId ||
                        item.templateId ||
                        'STEP'
                      ).toUpperCase()}`;
                      const prev = groupCounts.get(signature);
                      const computedOccurrence = prev ? prev.count + 1 : 1;
                      const computedPrevId = prev ? prev.lastId : null;
                      groupCounts.set(signature, {
                        count: computedOccurrence,
                        lastId: item.falloutId,
                      });

                      const rawDetailCount = Number(item.details?.occurrenceCount ?? 0);
                      const occurrenceCount =
                        Number.isFinite(rawDetailCount) && rawDetailCount > 0
                          ? rawDetailCount
                          : computedOccurrence;
                      const isRepeat =
                        item.details?.isRepeatFallout === true ||
                        item.details?.repeatFallout === true ||
                        occurrenceCount > 1;
                      const previousFalloutId =
                        typeof item.details?.previousFalloutId === 'string' &&
                        item.details.previousFalloutId.trim() !== ''
                          ? item.details.previousFalloutId
                          : computedPrevId;

                      metaById.set(item.falloutId, {
                        occurrenceCount,
                        isRepeat,
                        previousFalloutId,
                      });
                    }

                    const totalDowntimeMs = allFallouts.reduce((acc, item) => {
                      if (typeof item.mttrMs === 'number' && item.mttrMs > 0) {
                        return acc + item.mttrMs;
                      }
                      const startMs = Date.parse(item.openedAt || item.createdAt || '');
                      if (!Number.isFinite(startMs)) return acc;
                      const endMs = item.resolvedAt ? Date.parse(item.resolvedAt) : Date.now();
                      return acc + Math.max(0, endMs - startMs);
                    }, 0);

                    const repeatEpisodes = allFallouts.filter(
                      (item) => metaById.get(item.falloutId)?.isRepeat,
                    ).length;

                    return (
                      <div id="fallout-history" className="space-y-3 scroll-mt-24">
                        {/* Cumulative Fallout Time Summary Banner */}
                        {allFallouts.length > 1 && (
                          <div className="rounded-2xl border border-[#D7AEFB]/60 dark:border-[#7627BB]/50 bg-[#F3E8FD]/55 dark:bg-[#2D1B3E]/45 px-4 py-3 flex flex-wrap items-center justify-between gap-2 text-xs">
                            <div className="flex flex-wrap items-center gap-2 text-[#1F1F1F] dark:text-[#E3E3E3]">
                              <Repeat className="w-4 h-4 text-[#7627BB] dark:text-[#D7AEFB] shrink-0" />
                              <span className="font-semibold">
                                {allFallouts.length} Fallout Episodes on this Order
                              </span>
                              <span className="text-[#5F6368] dark:text-[#9AA0A6]">·</span>
                              <span className="tabular-nums">
                                Total Fallout Downtime:{' '}
                                <strong className="text-[#1F1F1F] dark:text-white">
                                  {formatDurationMs(totalDowntimeMs)}
                                </strong>
                              </span>
                            </div>
                            {repeatEpisodes > 0 && (
                              <span className="inline-flex items-center gap-1 rounded-full bg-[#7627BB] text-white dark:bg-[#D7AEFB] dark:text-[#2D1B3E] px-2.5 py-0.5 text-[11px] font-semibold">
                                {repeatEpisodes} Repeat (Boomerang)
                              </span>
                            )}
                          </div>
                        )}

                        {orderedEpisodes.map((flt) => {
                          const merged = mergedInto.get(flt.falloutId) ?? [];
                          const activeIdx = falloutStageIndex(flt.falloutStatus);
                          const resolved = flt.falloutStatus === 'RESOLVED';
                          const meta = metaById.get(flt.falloutId) ?? {
                            occurrenceCount: 1,
                            isRepeat: false,
                            previousFalloutId: null,
                          };

                          return (
                            <div
                              key={flt.falloutId}
                              className={`rounded-2xl border p-5 space-y-4 ${
                                resolved
                                  ? 'border-[#1E8E3E]/25 bg-[#E6F4EA]/50 dark:bg-[#132E1C]/40'
                                  : meta.isRepeat
                                    ? 'border-[#7627BB]/40 bg-[#FCE8E6]/60 dark:bg-[#3C1919]/40'
                                    : 'border-[#D93025]/30 bg-[#FCE8E6]/60 dark:bg-[#3C1919]/40'
                              }`}
                            >
                              {merged.length > 0 && (
                                <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                                  Also detected by {merged.length === 1 ? 'a domain event' : `${merged.length} domain events`}{' '}
                                  ({merged.map((m) => m.errorCode || 'error').join(', ')}) and merged into this case; not
                                  counted as a separate episode.
                                </p>
                              )}
                              <div className="flex flex-wrap items-start justify-between gap-3">
                                <div className="flex items-start gap-3">
                                  <ShieldAlert
                                    className={`w-5 h-5 mt-0.5 shrink-0 ${
                                      resolved
                                        ? 'text-[#137333] dark:text-[#81C995]'
                                        : 'text-[#C5221F] dark:text-[#F28B82]'
                                    }`}
                                  />
                                  <div className="space-y-1">
                                    <div className="flex flex-wrap items-center gap-2">
                                      <div className="text-sm font-semibold text-[#1F1F1F] dark:text-white">
                                        {resolved ? 'Fallout resolved' : 'Fallout'}
                                        {flt.failedActivityId || flt.templateId ? ` in ${flt.failedActivityId || flt.templateId}` : ''}
                                        {flt.errorCode ? (
                                          <span className="font-mono text-xs ml-1.5 opacity-85">
                                            · {flt.errorCode}
                                          </span>
                                        ) : null}
                                      </div>

                                      {meta.isRepeat && (
                                        <span className="inline-flex items-center gap-1 rounded-full bg-[#F3E8FD] dark:bg-[#2D1B3E] border border-[#D7AEFB]/70 dark:border-[#7627BB]/60 px-2.5 py-0.5 text-[11px] font-semibold text-[#7627BB] dark:text-[#D7AEFB]">
                                          <Repeat className="w-3 h-3 shrink-0" />
                                          Repeat #{meta.occurrenceCount} · Returned After Prior Fix
                                        </span>
                                      )}

                                      {meta.isRepeat && meta.previousFalloutId && (
                                        <span className="rounded-full bg-white/85 dark:bg-[#1E1F20] border border-[#DDE3EA] dark:border-[#333639] px-2 py-0.5 font-mono text-[10px] text-[#5F6368] dark:text-[#9AA0A6]">
                                          Previous: {meta.previousFalloutId}
                                        </span>
                                      )}
                                    </div>
                                    {!resolved && falloutPlacementText((flt.details?.placedBy as string | undefined) ?? null, flt.failedActivityId) && (
                                      <div className="text-xs text-[#5F6368] dark:text-[#9AA0A6]" data-testid="fallout-placement">
                                        {falloutPlacementText((flt.details?.placedBy as string | undefined) ?? null, flt.failedActivityId)}
                                      </div>
                                    )}
                                    <div className="text-xs text-[#444746] dark:text-[#C4C7C5]">
                                      Assigned team:{' '}
                                      <strong>{prettifyName(flt.assignedGroup || 'Operations')}</strong>
                                      {flt.resolutionAction && (
                                        <> · Resolution: {prettifyName(flt.resolutionAction)}</>
                                      )}
                                    </div>
                                  </div>
                                </div>

                                <div className="flex flex-wrap items-center gap-2">
                                  {resolved &&
                                    (() => {
                                      const attrState = String(
                                        entity.attributes?.fallout_recovery_state ?? '',
                                      ).toUpperCase();
                                      const hasProgressed =
                                        attrState === 'RECOVERED' ||
                                        entity.status === 'COMPLETED' ||
                                        entity.status === 'CANCELLED' ||
                                        Boolean(
                                          flt.resolvedAt &&
                                            entity.lastEventTime &&
                                            Date.parse(entity.lastEventTime) >
                                              Date.parse(flt.resolvedAt) + 5000,
                                        );
                                      // A later fallout that names this one as its predecessor means the fix did not hold:
                                      // never call that "recovered".
                                      const recurrence = allFallouts.find(
                                        (o) => o.falloutId !== flt.falloutId && o.details?.previousFalloutId === flt.falloutId,
                                      );
                                      if (recurrence) {
                                        const gapMs = flt.resolvedAt
                                          ? Date.parse(recurrence.openedAt || recurrence.createdAt || '') - Date.parse(flt.resolvedAt)
                                          : NaN;
                                        return (
                                          <span className="rounded-full px-3 py-0.5 text-[11px] font-semibold bg-[#FCE8E6] text-[#C5221F] dark:bg-[#3C1919] dark:text-[#F28B82]">
                                            Fix didn&apos;t hold{Number.isFinite(gapMs) && gapMs > 0 ? ` · returned in ${formatDurationMs(gapMs)}` : ' · returned'}
                                          </span>
                                        );
                                      }
                                      const isStalled =
                                        attrState === 'STALLED' ||
                                        (!hasProgressed &&
                                          Boolean(
                                            flt.resolvedAt &&
                                              Date.now() - Date.parse(flt.resolvedAt) > 15 * 60 * 1000,
                                          ));
                                      return (
                                        <span
                                          className={`rounded-full px-3 py-0.5 text-[11px] font-semibold ${
                                            isStalled
                                              ? 'bg-[#FCE8E6] text-[#C5221F] dark:bg-[#3C1919] dark:text-[#F28B82]'
                                              : hasProgressed
                                                ? 'bg-[#E6F4EA] text-[#137333] dark:bg-[#132E1C] dark:text-[#81C995]'
                                                : 'bg-[#FEF7E0] text-[#B06000] dark:bg-[#332609] dark:text-[#FDD663]'
                                          }`}
                                        >
                                          {isStalled
                                            ? 'Stalled Post-Resolve'
                                            : hasProgressed
                                              ? 'Recovered & Moving Forward'
                                              : 'Awaiting Forward Progress'}
                                        </span>
                                      );
                                    })()}
                                  {flt.mttrMs !== null && (
                                    <span className="rounded-full bg-white/90 dark:bg-[#1E1F20] border border-[#E0E6F0] dark:border-[#333639] px-3 py-0.5 text-[11px] font-medium tabular-nums text-[#444746] dark:text-[#C4C7C5]">
                                      Resolved in {formatDurationMs(flt.mttrMs)}
                                    </span>
                                  )}
                                </div>
                              </div>

                              {/* 4-Stage Mini Resolution Track: only for open episodes. A resolved episode is history;
                                  its header line (resolution + time to resolve) says everything needed. */}
                              {!resolved && (
                              <div className="grid grid-cols-2 sm:grid-cols-4 gap-3">
                                {FALLOUT_STAGES.map((fs, i) => {
                                  const done = i <= activeIdx;
                                  return (
                                    <div key={fs.key} className="space-y-1.5">
                                      <div
                                        className={`h-1.5 rounded-full ${
                                          done
                                            ? resolved
                                              ? 'bg-[#1E8E3E]'
                                              : 'bg-[#D93025]'
                                            : 'bg-[#DDE3EA] dark:bg-[#333639]'
                                        }`}
                                      />
                                      <div
                                        className={`text-[11px] font-medium ${
                                          done
                                            ? 'text-[#1F1F1F] dark:text-white'
                                            : 'text-[#5F6368] dark:text-[#9AA0A6]'
                                        }`}
                                      >
                                        {fs.label}
                                      </div>
                                    </div>
                                  );
                                })}
                              </div>
                              )}
                            </div>
                          );
                        })}
                      </div>
                    );
                  })()}

                {/* Fulfillment-Grouped Multi-Item Panel (when viewing Root Sales Order with child line items) */}
                {!isLineItemView && childItemOverviews.length > 0 && (
                  <div className="pt-2 border-t border-[#E0E6F0]/80 dark:border-[#333639] space-y-5">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div>
                        <h2 className="font-display text-sm font-bold text-[#1F1F1F] dark:text-white flex items-center gap-2">
                          <Package className="w-4 h-4 text-[#1A73E8] dark:text-[#8AB4F8]" />
                          Order Items by Fulfillment ({childItemOverviews.length})
                        </h2>
                        <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6] mt-0.5">
                          Live Fulfillment, Provisioning &amp; Billing status per line item — click any card to inspect its milestone stepper and SLA clocks.
                        </p>
                      </div>
                    </div>

                    <div className="space-y-5">
                      {groupedChildItems.map((grp) => {
                        const GroupIcon =
                          grp.key === 'SHIP_TO_HOME'
                            ? Truck
                            : grp.key === 'IN_STORE_PICKUP'
                              ? Store
                              : Zap;
                        const groupTone =
                          grp.key === 'SHIP_TO_HOME'
                            ? 'bg-[#E8F0FE] text-[#1967D2] dark:bg-[#004A77]/70 dark:text-[#C2E7FF]'
                            : grp.key === 'IN_STORE_PICKUP'
                              ? 'bg-[#E6F4EA] text-[#137333] dark:bg-[#132E1C] dark:text-[#81C995]'
                              : 'bg-[#F3E8FD] text-[#7627BB] dark:bg-[#2D1B3E] dark:text-[#D7AEFB]';
                        const uniqueStores =
                          grp.key === 'IN_STORE_PICKUP'
                            ? Array.from(
                                new Set(
                                  grp.items
                                    .map((it) => it.storeLocation)
                                    .filter((loc): loc is string => Boolean(loc && loc.trim())),
                                ),
                              )
                            : [];

                        return (
                          <div key={grp.key} className="space-y-3">
                            {/* Fulfillment Group Header */}
                            <div className="flex flex-wrap items-center gap-2">
                              <span
                                className={`inline-flex items-center justify-center w-7 h-7 rounded-xl ${groupTone}`}
                              >
                                <GroupIcon className="w-3.5 h-3.5" />
                              </span>
                              <span className="font-display text-xs font-bold text-[#1F1F1F] dark:text-white">
                                {grp.title}
                              </span>
                              <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2.5 py-0.5 text-[11px] font-semibold text-[#444746] dark:text-[#C4C7C5] tabular-nums">
                                {grp.items.length} {grp.items.length === 1 ? 'item' : 'items'}
                              </span>
                              {uniqueStores.map((loc) => (
                                <span
                                  key={loc}
                                  className="inline-flex items-center gap-1 rounded-full bg-[#E6F4EA]/80 dark:bg-[#132E1C]/80 px-2.5 py-0.5 text-[11px] font-medium text-[#137333] dark:text-[#81C995]"
                                >
                                  <MapPin className="w-3 h-3 shrink-0" />
                                  {loc}
                                </span>
                              ))}
                            </div>

                            {/* Item Cards Grid */}
                            <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
                              {grp.items.map((item) => {
                                const linePart = item.entityKey.includes(':')
                                  ? item.entityKey.split(':')[1]
                                  : item.entityKey;
                                const itemStatus = humanStatusLabel(
                                  item.status,
                                  item.hasActiveFallout,
                                  item.health,
                                );
                                const hasAlert = isItemNeedingAttention(
                                  item.status,
                                  item.hasActiveFallout,
                                );
                                const etaText = item.closedAt
                                  ? `Completed ${formatShortTime(item.closedAt)}`
                                  : item.predictedP50At
                                    ? `Est. ${formatShortTime(item.predictedP50At)}`
                                    : null;

                                return (
                                  <div
                                    key={item.entityKey}
                                    role="button"
                                    tabIndex={0}
                                    onClick={() => openOrder(item.entityKey, entity.customerId)}
                                    onKeyDown={(e) => {
                                      if (e.key === 'Enter' || e.key === ' ') {
                                        e.preventDefault();
                                        openOrder(item.entityKey, entity.customerId);
                                      }
                                    }}
                                    className={`group text-left rounded-[20px] border p-4 space-y-3.5 cursor-pointer transition shadow-[0_1px_2px_rgba(16,24,40,0.03)] hover:shadow-md ${
                                      hasAlert
                                        ? 'border-[#D93025]/35 bg-[#FCE8E6]/25 dark:bg-[#3C1919]/20 hover:border-[#D93025]/60'
                                        : 'border-[#E0E6F0] dark:border-[#333639] bg-[#F8FAFD] dark:bg-[#131314] hover:border-[#1A73E8]/50 dark:hover:border-[#8AB4F8]/50'
                                    }`}
                                  >
                                    {/* Card Top Row: Title + Line ID + Fulfillment/Store + Status & ETA */}
                                    <div className="flex items-start justify-between gap-3">
                                      <div className="space-y-1.5 min-w-0">
                                        <div className="flex flex-wrap items-center gap-2">
                                          <span className="font-display text-sm font-bold text-[#1F1F1F] dark:text-white group-hover:text-[#1A73E8] dark:group-hover:text-[#8AB4F8] transition truncate">
                                            {item.displayTitle || prettifyName(item.itemType)}
                                          </span>
                                          <span className="rounded-full bg-[#F3E8FD] dark:bg-[#2D1B3E] px-2 py-0.5 font-mono text-[10px] font-semibold text-[#7627BB] dark:text-[#D7AEFB]">
                                            {linePart}
                                          </span>
                                        </div>

                                        <div className="flex flex-wrap items-center gap-1.5 text-[11px] text-[#5F6368] dark:text-[#9AA0A6]">
                                          <span className="inline-flex items-center gap-1 rounded-full bg-white dark:bg-[#1E1F20] border border-[#E0E6F0] dark:border-[#333639] px-2 py-0.5 font-medium text-[#444746] dark:text-[#C4C7C5]">
                                            <GroupIcon className="w-3 h-3 opacity-75" />
                                            {item.fulfillmentLabel || grp.title}
                                          </span>
                                          {item.storeLocation && (
                                            <span className="inline-flex items-center gap-1 rounded-full bg-[#E6F4EA]/75 dark:bg-[#132E1C]/75 px-2 py-0.5 font-medium text-[#137333] dark:text-[#81C995]">
                                              <MapPin className="w-3 h-3 shrink-0" />
                                              {item.storeLocation}
                                            </span>
                                          )}
                                          {item.totalSteps > 0 && (
                                            <span className="tabular-nums pl-0.5">
                                              {item.completedSteps}/{item.totalSteps} steps
                                            </span>
                                          )}
                                        </div>
                                      </div>

                                      <div className="flex flex-col items-end gap-1 shrink-0">
                                        <span
                                          className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[11px] font-semibold ${itemStatus.badgeClass}`}
                                        >
                                          <span
                                            className={`w-1.5 h-1.5 rounded-full ${itemStatus.dotClass}`}
                                          />
                                          {itemStatus.label}
                                        </span>
                                        {itemStatus.fallout && <FalloutBadge />}
                                        {etaText && (
                                          <span className="text-[10px] font-mono tabular-nums text-[#5F6368] dark:text-[#9AA0A6]">
                                            {etaText}
                                          </span>
                                        )}
                                      </div>
                                    </div>

                                    {/* Per-Item Multi-Track Status Pills (Fulfillment · Provisioning · Billing) */}
                                    {item.tracks.length > 0 ? (
                                      <div className="flex flex-wrap items-stretch gap-2">
                                        {item.tracks.map((tr) => {
                                          const ts = trackStatusStyle(tr.status);
                                          const statusDetail =
                                            ts.isIssue && tr.lastErrorCode
                                              ? `${ts.shortLabel} · ${tr.lastErrorCode}`
                                              : ts.isDone
                                                ? tr.currentStepName || 'Completed'
                                                : tr.currentStepName || ts.shortLabel;
                                          const tooltip = `${tr.label}: ${tr.status}${
                                            tr.totalSteps > 0
                                              ? ` (${tr.completedSteps}/${tr.totalSteps})`
                                              : ''
                                          }${tr.currentStepName ? ` — ${tr.currentStepName}` : ''}${
                                            tr.lastErrorCode ? ` · Error: ${tr.lastErrorCode}` : ''
                                          }${
                                            tr.assignedQueue
                                              ? ` · Queue: ${prettifyName(tr.assignedQueue)}`
                                              : ''
                                          }`;

                                          return (
                                            <div
                                              key={`${item.entityKey}-${tr.domain}`}
                                              title={tooltip}
                                              className={`inline-flex flex-col justify-center rounded-xl border px-2.5 py-1.5 text-[11px] leading-tight min-w-[130px] flex-1 ${ts.pillClass}`}
                                            >
                                              <div className="flex items-center justify-between gap-2">
                                                <span className="inline-flex items-center gap-1.5 font-semibold">
                                                  {ts.isDone ? (
                                                    <Check className="w-3 h-3 stroke-[2.75] shrink-0" />
                                                  ) : ts.isIssue ? (
                                                    <AlertTriangle className="w-3 h-3 shrink-0" />
                                                  ) : (
                                                    <span
                                                      className={`w-1.5 h-1.5 rounded-full shrink-0 ${ts.dotClass}`}
                                                    />
                                                  )}
                                                  <span>{tr.label}</span>
                                                </span>
                                                {tr.totalSteps > 0 && (
                                                  <span className="font-mono text-[10px] opacity-80 tabular-nums">
                                                    {tr.completedSteps}/{tr.totalSteps}
                                                  </span>
                                                )}
                                              </div>
                                              <div className="mt-0.5 text-[10px] font-medium opacity-90 truncate">
                                                {statusDetail}
                                              </div>
                                            </div>
                                          );
                                        })}
                                      </div>
                                    ) : item.currentStepName ? (
                                      <div className="text-xs text-[#444746] dark:text-[#C4C7C5]">
                                        Current step:{' '}
                                        <span className="font-semibold text-[#1F1F1F] dark:text-white">
                                          {item.currentStepName}
                                        </span>
                                      </div>
                                    ) : null}

                                    {/* Bottom Row: Companion Order Chips + Inspect Milestones CTA */}
                                    <div className="flex flex-wrap items-center justify-between gap-2 pt-1 border-t border-[#E0E6F0]/70 dark:border-[#333639]/80">
                                      <div className="flex flex-wrap items-center gap-1.5">
                                        {item.linkedCompanionKeys.map((compKey) => (
                                          <button
                                            key={compKey}
                                            type="button"
                                            onClick={(e) => {
                                              e.stopPropagation();
                                              openOrder(compKey, entity.customerId);
                                            }}
                                            className="inline-flex items-center gap-1 rounded-full bg-white dark:bg-[#1E1F20] border border-[#DDE3EA] dark:border-[#333639] hover:border-[#1A73E8] dark:hover:border-[#8AB4F8] hover:bg-[#E8F0FE]/70 dark:hover:bg-[#004A77]/50 px-2.5 py-0.5 font-mono text-[10px] font-semibold text-[#1967D2] dark:text-[#8AB4F8] transition"
                                            title={`Open linked companion order ${compKey}`}
                                          >
                                            <Link2 className="w-2.5 h-2.5 shrink-0" />
                                            {compKey}
                                          </button>
                                        ))}
                                      </div>

                                      <span className="inline-flex items-center gap-1 text-[11px] font-semibold text-[#1A73E8] dark:text-[#8AB4F8] ml-auto group-hover:translate-x-0.5 transition-transform">
                                        Inspect milestones
                                        <ArrowRight className="w-3 h-3" />
                                      </span>
                                    </div>
                                  </div>
                                );
                              })}
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  </div>
                )}
              </div>
            )}

            {/* TAB 2: LINKED ORDERS (Strictly Order-Scoped Line Items & Companion BPMNs) */}
            {detailTab === 'linked' &&
              (() => {
                const relByOtherKey = new Map<
                  string,
                  { label: string; rawType: string; isCompanion: boolean }
                >();
                for (const rel of sameOrderTimeline?.relationships ?? []) {
                  const otherKey =
                    rel.sourceEntityKey === entity.entityKey
                      ? rel.targetEntityKey
                      : rel.sourceEntityKey;
                  const rt = (rel.relationType || '').toUpperCase();
                  const label =
                    rt === 'TRIGGERED_BY_ORDER' || rt === 'TRIGGERED_BY_ITEM'
                      ? rel.targetEntityKey === entity.entityKey
                        ? 'Spawned Companion Order'
                        : 'Parent Sales Order'
                      : rt === 'BUNDLED_FEATURE' || rt === 'BUNDLED_LINE_ITEM'
                        ? 'Bundled Feature / Trade-In'
                        : rt === 'CHANGE_ORDER_OF'
                          ? 'Supplemental Change Order'
                          : rt === 'CHILD_WORK_ORDER'
                            ? 'Internal Work Order'
                            : rt === 'CHILD_ITEM_OF'
                              ? rel.targetEntityKey === entity.entityKey
                                ? 'Line Item'
                                : 'Parent Order'
                              : prettifyName(rt);
                  const isComp =
                    rt === 'TRIGGERED_BY_ORDER' ||
                    rt === 'TRIGGERED_BY_ITEM' ||
                    rt === 'BUNDLED_FEATURE' ||
                    rt === 'BUNDLED_LINE_ITEM' ||
                    rt === 'CHANGE_ORDER_OF' ||
                    rt === 'CHILD_WORK_ORDER';
                  relByOtherKey.set(otherKey, { label, rawType: rt, isCompanion: isComp });
                }

                const isInternalCompanion = (sib: EntitySummaryDto): boolean => {
                  const ot = (sib.orderType || '').toUpperCase();
                  const el = (sib.entityLevel || '').toUpperCase();
                  const sameOrder =
                    sib.entityKey === rootOrderNum ||
                    sib.entityKey.startsWith(`${rootOrderNum}:`);
                  if (
                    sameOrder &&
                    !ot.startsWith('INTERNAL_') &&
                    ot !== 'DEVICE_TRADE_IN' &&
                    !ot.startsWith('SUPP_')
                  ) {
                    return false;
                  }
                  return (
                    ot.startsWith('INTERNAL_') ||
                    ot === 'DEVICE_TRADE_IN' ||
                    ot.startsWith('SUPP_') ||
                    el === 'INTERNAL_PROMO' ||
                    el === 'TRADE_IN' ||
                    el === 'CHANGE_ORDER' ||
                    Boolean(relByOtherKey.get(sib.entityKey)?.isCompanion)
                  );
                };

                const isInternalOnly = (sib: EntitySummaryDto): boolean => {
                  const vis = String(sib.attributes?.audience_visibility ?? '').toUpperCase();
                  return vis === 'INTERNAL_ONLY';
                };

                const visibleEntities = scopedOrderEntities.filter((sib) => {
                  if (linkedAudience === 'CUSTOMER') return !isInternalOnly(sib);
                  if (linkedAudience === 'INTERNAL') {
                    return isInternalCompanion(sib) || sib.entityKey === entity.entityKey;
                  }
                  return true;
                });

                const companionItems = visibleEntities.filter((sib) => isInternalCompanion(sib));
                const orderItems = visibleEntities.filter((sib) => !isInternalCompanion(sib));

                const renderLinkedCard = (sib: EntitySummaryDto) => {
                  const active = sib.entityKey === entity.entityKey;
                  const st = humanStatusLabel(sib.status, sib.hasActiveFallout, sib.health);
                  const relInfo = relByOtherKey.get(sib.entityKey);
                  const internalOnly = isInternalOnly(sib);
                  const owningTeam = sib.attributes?.internal_owning_team
                    ? String(sib.attributes.internal_owning_team)
                    : null;

                  return (
                    <button
                      key={sib.entityKey}
                      type="button"
                      onClick={() => openOrder(sib.entityKey, sib.customerId)}
                      className={`text-left rounded-2xl border p-4 transition ${
                        active
                          ? 'border-[#1A73E8] bg-[#E8F0FE]/70 dark:bg-[#004A77]/40 ring-1 ring-[#1A73E8]/30'
                          : 'border-[#E0E6F0] dark:border-[#333639] bg-[#F8FAFD] dark:bg-[#131314] hover:border-[#AECBFA] dark:hover:border-[#5F6368]'
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-xs font-semibold text-[#1F1F1F] dark:text-white truncate">
                          {friendlyEntityTitle(sib)}
                        </span>
                        <span
                          className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[10px] font-semibold shrink-0 ${st.badgeClass}`}
                        >
                          <span className={`w-1.5 h-1.5 rounded-full ${st.dotClass}`} />
                          {st.label}
                        </span>
                        {st.fallout && <FalloutBadge small />}
                      </div>
                      <div className="mt-1.5 flex items-center justify-between gap-2 text-[11px] font-mono text-[#5F6368] dark:text-[#9AA0A6]">
                        <span className="truncate">{sib.entityKey}</span>
                        {sib.orderType && (
                          <span className="text-[10px] opacity-75 truncate">{sib.orderType}</span>
                        )}
                      </div>
                      <div className="mt-2.5 flex flex-wrap items-center justify-between gap-2">
                        <div className="flex flex-wrap items-center gap-1.5">
                          {relInfo && (
                            <span className="inline-flex items-center gap-1 rounded-full bg-white dark:bg-[#1E1F20] border border-[#DDE3EA] dark:border-[#333639] px-2 py-0.5 text-[10px] font-medium text-[#1967D2] dark:text-[#8AB4F8]">
                              <Link2 className="w-2.5 h-2.5" />
                              {relInfo.label}
                            </span>
                          )}
                          {internalOnly ? (
                            <span className="inline-flex items-center gap-1 rounded-full bg-[#F3E8FD] dark:bg-[#2D1B3E] px-2 py-0.5 text-[10px] font-medium text-[#7627BB] dark:text-[#D7AEFB]">
                              <EyeOff className="w-2.5 h-2.5" />
                              Internal Ops Only
                            </span>
                          ) : isInternalCompanion(sib) ? (
                            <span className="inline-flex items-center gap-1 rounded-full bg-[#E6F4EA] dark:bg-[#132E1C] px-2 py-0.5 text-[10px] font-medium text-[#137333] dark:text-[#81C995]">
                              <Eye className="w-2.5 h-2.5" />
                              Customer &amp; Ops
                            </span>
                          ) : null}
                          {owningTeam && (
                            <span className="text-[10px] text-[#5F6368] dark:text-[#9AA0A6]">
                              · {owningTeam}
                            </span>
                          )}
                        </div>
                        <span className="text-[11px] font-semibold text-[#1A73E8] dark:text-[#8AB4F8] ml-auto">
                          {active ? 'Viewing' : 'Track →'}
                        </span>
                      </div>
                    </button>
                  );
                };

                return (
                  <div className="p-6 space-y-5">
                    <div className="flex flex-wrap items-center justify-between gap-3">
                      <div>
                        <h2 className="font-display text-sm font-bold text-[#1F1F1F] dark:text-white flex items-center gap-2">
                          <Link2 className="w-4 h-4 text-[#1A73E8] dark:text-[#8AB4F8]" />
                          Inside Order #{rootOrderNum} &amp; Linked Companion Workflows
                        </h2>
                        <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6] mt-0.5">
                          Line items inside this specific order plus any linked companion/internal BPMNs (Insurance, Trade-In, Installs, Change Orders).
                        </p>
                      </div>

                      <div className="inline-flex items-center rounded-full bg-[#F0F4F9] dark:bg-[#131314] border border-[#E0E6F0] dark:border-[#333639] p-0.5 text-xs">
                        {[
                          { id: 'ALL' as const, label: `All (${scopedOrderEntities.length})` },
                          { id: 'CUSTOMER' as const, label: 'Customer View' },
                          { id: 'INTERNAL' as const, label: 'Internal / Companion' },
                        ].map((aud) => (
                          <button
                            key={aud.id}
                            type="button"
                            onClick={() => setLinkedAudience(aud.id)}
                            className={`rounded-full px-3.5 py-1 font-medium transition ${
                              linkedAudience === aud.id
                                ? 'bg-white dark:bg-[#282A2C] text-[#1F1F1F] dark:text-white shadow-sm font-semibold'
                                : 'text-[#5F6368] dark:text-[#9AA0A6]'
                            }`}
                          >
                            {aud.label}
                          </button>
                        ))}
                      </div>
                    </div>

                    {visibleEntities.length === 0 ? (
                      <div className="py-12 text-center text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                        No linked line items or companion workflows match this audience view.
                      </div>
                    ) : (
                      <div className="space-y-5">
                        {orderItems.length > 0 && (
                          <div className="space-y-2.5">
                            <div className="text-[11px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
                              Order &amp; Line Items ({orderItems.length})
                            </div>
                            <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-3 gap-3.5">
                              {orderItems.map(renderLinkedCard)}
                            </div>
                          </div>
                        )}

                        {companionItems.length > 0 && (
                          <div className="space-y-2.5">
                            <div className="text-[11px] font-semibold uppercase tracking-wider text-[#1967D2] dark:text-[#8AB4F8]">
                              Linked Companion &amp; Internal BPMNs ({companionItems.length})
                            </div>
                            <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-3 gap-3.5">
                              {companionItems.map(renderLinkedCard)}
                            </div>
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                );
              })()}

            {/* TAB 3: ACCOUNT ORDERS (All Orders for Customer Account #) */}
            {detailTab === 'account' &&
              (() => {
                if (!entity.customerId) {
                  return (
                    <div className="p-12 text-center text-sm text-[#5F6368] dark:text-[#9AA0A6]">
                      This order is not associated with a customer account ID.
                    </div>
                  );
                }

                if (!customerOrders) {
                  return (
                    <div className="p-12 text-center text-sm text-[#5F6368] dark:text-[#9AA0A6]">
                      Loading orders for Account #{entity.customerId}...
                    </div>
                  );
                }

                const filteredAcctOrders = customerOrders.orders.filter((o) => {
                  const st = (o.status || '').toUpperCase();
                  if (accountOrdersFilter === 'ACTIVE') {
                    return st !== 'COMPLETED' && st !== 'CANCELLED';
                  }
                  if (accountOrdersFilter === 'ATTENTION') {
                    return (
                      o.hasActiveFallout ||
                      ['WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED'].includes(st)
                    );
                  }
                  if (accountOrdersFilter === 'COMPLETED') {
                    return st === 'COMPLETED' || st === 'CANCELLED';
                  }
                  return true;
                });

                return (
                  <div>
                    <div className="px-6 py-4 border-b border-[#E0E6F0]/80 dark:border-[#333639] flex flex-wrap items-center justify-between gap-3">
                      <div className="space-y-1">
                        <div className="flex flex-wrap items-center gap-2">
                          <h2 className="font-display text-sm font-bold text-[#1F1F1F] dark:text-white flex items-center gap-2">
                            <User className="w-4 h-4 text-[#1A73E8] dark:text-[#8AB4F8]" />
                            Account #{customerOrders.accountId}
                          </h2>
                          {customerOrders.accountType && (
                            <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2.5 py-0.5 text-[11px] font-semibold text-[#444746] dark:text-[#C4C7C5]">
                              {customerOrders.accountType}
                            </span>
                          )}
                          <span className="rounded-full bg-[#E8F0FE] dark:bg-[#004A77] px-2.5 py-0.5 text-[11px] font-semibold text-[#1967D2] dark:text-[#C2E7FF] tabular-nums">
                            {customerOrders.totalOrders} total · {customerOrders.activeOrders} active
                          </span>
                          {customerOrders.activeFallouts > 0 && (
                            <span className="rounded-full bg-[#FCE8E6] dark:bg-[#3C1919] px-2.5 py-0.5 text-[11px] font-semibold text-[#C5221F] dark:text-[#F28B82] tabular-nums">
                              {customerOrders.activeFallouts} fallout
                            </span>
                          )}
                        </div>
                        <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                          Complete order history for this customer account — click any row to track it.
                        </p>
                      </div>

                      <div className="flex flex-wrap items-center gap-1.5">
                        {(['ALL', 'ACTIVE', 'ATTENTION', 'COMPLETED'] as const).map((f) => {
                          const active = accountOrdersFilter === f;
                          return (
                            <button
                              key={f}
                              type="button"
                              onClick={() => setAccountOrdersFilter(f)}
                              className={`m3-chip ${active ? 'm3-chip-active' : 'm3-chip-idle'}`}
                            >
                              {active && <Check className="w-3 h-3 shrink-0" />}
                              {f === 'ALL'
                                ? `All (${customerOrders.orders.length})`
                                : f === 'ACTIVE'
                                  ? 'Active'
                                  : f === 'ATTENTION'
                                    ? 'Needs action'
                                    : 'Completed'}
                            </button>
                          );
                        })}
                      </div>
                    </div>

                    <div className="overflow-x-auto">
                      <table className="w-full text-left border-collapse">
                        <thead>
                          <tr className="border-b border-[#E0E6F0]/80 dark:border-[#333639] bg-[#F8FAFD]/70 dark:bg-[#131314]/40 text-[11px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
                            <th className="py-3 px-6">Order #</th>
                            <th className="py-3 px-4">Type &amp; Items</th>
                            <th className="py-3 px-4">Status</th>
                            <th className="py-3 px-4">Placed</th>
                            <th className="py-3 px-6 text-right">Action</th>
                          </tr>
                        </thead>
                        <tbody className="divide-y divide-[#E0E6F0]/60 dark:divide-[#333639]/70 text-xs">
                          {filteredAcctOrders.length === 0 ? (
                            <tr>
                              <td colSpan={5} className="py-12 text-center text-[#5F6368]">
                                No orders match this filter for Account #{customerOrders.accountId}.
                              </td>
                            </tr>
                          ) : (
                            filteredAcctOrders.map((ord) => {
                              const isCurrent = ord.orderId === rootOrderNum;
                              const st = humanStatusLabel(ord.status, ord.hasActiveFallout);
                              return (
                                <tr
                                  key={ord.orderId}
                                  onClick={() =>
                                    openOrder(ord.primaryEntityKey, customerOrders.accountId)
                                  }
                                  className={`cursor-pointer transition ${
                                    isCurrent
                                      ? 'bg-[#E8F0FE]/60 dark:bg-[#004A77]/30'
                                      : 'hover:bg-[#F8FAFD] dark:hover:bg-[#282A2C]/60'
                                  }`}
                                >
                                  <td className="py-3.5 px-6 whitespace-nowrap">
                                    <div className="flex items-center gap-2">
                                      <span className="font-mono text-[13px] font-semibold text-[#1F1F1F] dark:text-white">
                                        {ord.orderId}
                                      </span>
                                      {isCurrent && (
                                        <span className="rounded-full bg-[#1A73E8] text-white px-2 py-0 text-[10px] font-semibold">
                                          Viewing
                                        </span>
                                      )}
                                      {ord.isCompanionOrder && (
                                        <span className="rounded-full bg-[#F3E8FD] dark:bg-[#2D1B3E] text-[#7627BB] dark:text-[#D7AEFB] px-2 py-0 text-[10px] font-medium">
                                          Linked BPMN
                                        </span>
                                      )}
                                    </div>
                                    <div className="text-[11px] text-[#5F6368] dark:text-[#9AA0A6] mt-0.5">
                                      {ord.lineItemCount > 0
                                        ? `${ord.lineItemCount} line ${ord.lineItemCount === 1 ? 'item' : 'items'}`
                                        : 'Single order'}
                                      {ord.linkedCompanionCount > 0 &&
                                        ` · +${ord.linkedCompanionCount} companion`}
                                    </div>
                                  </td>
                                  <td className="py-3.5 px-4">
                                    <div className="font-medium text-[#1F1F1F] dark:text-[#E3E3E3]">
                                      {ord.orderType || 'Order'}
                                    </div>
                                    {ord.itemTypes.length > 0 && (
                                      <div className="text-[11px] text-[#5F6368] dark:text-[#9AA0A6] truncate max-w-[320px]">
                                        {ord.itemTypes.map((it) => prettifyName(it)).join(', ')}
                                      </div>
                                    )}
                                  </td>
                                  <td className="py-3.5 px-4 whitespace-nowrap">
                                    <span
                                      className={`inline-flex items-center gap-1.5 rounded-full px-2.5 py-0.5 text-[11px] font-semibold ${st.badgeClass}`}
                                    >
                                      <span className={`w-1.5 h-1.5 rounded-full ${st.dotClass}`} />
                                      {st.label}
                                    </span>
                                    {st.fallout && <FalloutBadge small />}
                                  </td>
                                  <td className="py-3.5 px-4 whitespace-nowrap font-mono text-[11px] tabular-nums text-[#5F6368] dark:text-[#9AA0A6]">
                                    {ord.createdAt ? formatShortTime(ord.createdAt) : '—'}
                                  </td>
                                  <td className="py-3.5 px-6 text-right whitespace-nowrap">
                                    <span className="text-xs font-semibold text-[#1A73E8] dark:text-[#8AB4F8]">
                                      {isCurrent ? 'Current' : 'Track Order →'}
                                    </span>
                                  </td>
                                </tr>
                              );
                            })
                          )}
                        </tbody>
                      </table>
                    </div>
                  </div>
                );
              })()}

            {/* Timeline and "why" (spec 006, FR-012) */}
            {detailTab === 'why' && selectedEntityKey && <WhyPanel entityKey={selectedEntityKey} />}

            {/* TAB 4: TECHNICAL AUDIT (Lazy ClickHouse raw events fetch) */}
            {detailTab === 'audit' && (
              <div className="p-6 space-y-5">
                {/* Compact Technical Metadata Grid */}
                <div className="grid grid-cols-2 sm:grid-cols-4 gap-4 rounded-2xl bg-[#F8FAFD] dark:bg-[#131314] border border-[#E0E6F0]/80 dark:border-[#333639] p-4 text-xs font-mono">
                  <div>
                    <span className="font-sans text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6] block">
                      Blueprint
                    </span>
                    <span className="mt-0.5 block text-[#1F1F1F] dark:text-[#E3E3E3]">
                      {entity.blueprintId || '—'} @ v{entity.blueprintVersion ?? 1}
                    </span>
                  </div>
                  <div>
                    <span className="font-sans text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6] block">
                      Order / Item Type
                    </span>
                    <span className="mt-0.5 block text-[#1F1F1F] dark:text-[#E3E3E3]">
                      {entity.orderType || '—'} / {entity.itemType || '—'}
                    </span>
                  </div>
                  <div>
                    <span className="font-sans text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6] block">
                      Order Family
                    </span>
                    <span className="mt-0.5 block text-[#1F1F1F] dark:text-[#E3E3E3]">
                      {entity.orderFamily || '—'}
                    </span>
                  </div>
                  <div>
                    <span className="font-sans text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6] block">
                      Last Event
                    </span>
                    <span className="mt-0.5 block tabular-nums text-[#1F1F1F] dark:text-[#E3E3E3]">
                      {entity.lastEventTime ? formatShortTime(entity.lastEventTime) : '—'}
                    </span>
                  </div>
                </div>

                {/* Raw Events Header + BPMN Noise Toggle */}
                <div className="flex flex-wrap items-center justify-between gap-3">
                  <div className="flex items-center gap-2">
                    <Sparkles className="w-4 h-4 text-[#1A73E8] dark:text-[#8AB4F8]" />
                    <span className="text-xs font-semibold text-[#1F1F1F] dark:text-white">
                      Kafka &amp; Flowable Events (ClickHouse Audit)
                    </span>
                    <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2.5 py-0.5 text-[10px] font-semibold text-[#5F6368] dark:text-[#9AA0A6] tabular-nums">
                      {(syncedTimeline?.rawEvents ?? []).length} events
                    </span>
                  </div>

                  <label className="inline-flex items-center gap-2 text-xs text-[#444746] dark:text-[#C4C7C5] cursor-pointer select-none">
                    <input
                      type="checkbox"
                      checked={includeNoise}
                      onChange={(e) => setIncludeNoise(e.target.checked)}
                      className="rounded border-[#DDE3EA] dark:border-[#333639] text-[#1A73E8] focus:ring-[#1A73E8]"
                    />
                    Include BPMN noise
                  </label>
                </div>

                {timelineLoading || !isTimelineSynced ? (
                  <div className="py-10 text-center text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                    Loading raw audit events from ClickHouse...
                  </div>
                ) : (syncedTimeline?.rawEvents ?? []).length === 0 ? (
                  <div className="py-10 text-center text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                    {syncedTimeline?.rawEventsWarning ||
                      'No raw audit events recorded for this order yet.'}
                  </div>
                ) : (
                  <div className="space-y-2 max-h-[460px] overflow-y-auto pr-1">
                    {(syncedTimeline?.rawEvents ?? []).map((ev) => {
                      const expanded = expandedEventId === ev.eventId;
                      return (
                        <div
                          key={ev.eventId}
                          className="rounded-xl border border-[#E0E6F0] dark:border-[#333639] bg-[#F8FAFD]/60 dark:bg-[#131314]/60 px-3.5 py-2.5 text-[11px] font-mono"
                        >
                          <button
                            type="button"
                            onClick={() => setExpandedEventId(expanded ? null : ev.eventId)}
                            className="w-full text-left flex flex-wrap items-center justify-between gap-2"
                          >
                            <div className="flex flex-wrap items-center gap-2.5">
                              {expanded ? (
                                <ChevronDown className="w-3.5 h-3.5 text-[#5F6368]" />
                              ) : (
                                <ChevronRight className="w-3.5 h-3.5 text-[#5F6368]" />
                              )}
                              <span className="text-[#5F6368] dark:text-[#9AA0A6] tabular-nums">
                                {formatTimestamp(ev.eventTime)}
                              </span>
                              <span className="font-semibold text-[#1F1F1F] dark:text-white">
                                {ev.eventType || 'EVENT'}
                              </span>
                              <span className="text-[#1967D2] dark:text-[#8AB4F8]">
                                {ev.sourceTopic || ev.sourceDomain}
                              </span>
                              {ev.noise && (
                                <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2 py-0 text-[10px] text-[#5F6368] dark:text-[#9AA0A6]">
                                  noise
                                </span>
                              )}
                            </div>
                            <span className="text-[#5F6368] dark:text-[#9AA0A6]">
                              {ev.processInstanceId
                                ? `${ev.processInstanceId}${
                                    ev.parentProcessInstanceId
                                      ? ` ← ${ev.parentProcessInstanceId}`
                                      : ''
                                  }`
                                : ev.eventId}
                            </span>
                          </button>

                          {expanded && ev.payloadJson && (
                            <pre className="mt-2.5 rounded-xl bg-[#131314] text-[#E3E3E3] border border-[#333639] p-3 overflow-x-auto text-[11px] leading-relaxed max-h-64">
                              {(() => {
                                try {
                                  return JSON.stringify(JSON.parse(ev.payloadJson), null, 2);
                                } catch {
                                  return ev.payloadJson;
                                }
                              })()}
                            </pre>
                          )}
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>
            )}
          </div>
        </>
      )}
    </div>
  );
};
