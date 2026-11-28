import { describe, expect, it } from 'vitest';
import type { MilestoneTemplateRecord } from '../../../api/types';
import {
  buildNodeFromTemplate,
  parseFailureDetection,
  serializeFailureDetection,
} from '../workflowModels';

describe('Adapter failureDetection & milestone exception round-trip (ADR-014)', () => {
  it('defaults to AUTO mode with errorCodePresent=true and ORDER_CANCELLED lifecycle cancel when omitted', () => {
    const parsed = parseFailureDetection(undefined);
    expect(parsed.mode).toBe('AUTO');
    expect(parsed.errorCodePresent).toBe(true);
    expect(parsed.ignoreErrorCodes).toEqual(['0', 'OK', 'NONE', 'SUCCESS']);
    expect(parsed.nonBlockingEventTypes).toEqual([]);
    expect(parsed.lifecycleCancelEvents).toEqual(['ORDER_CANCELLED']);
  });

  it('preserves unmodelled adapter failureDetection keys losslessly on save', () => {
    const stored = {
      mode: 'AUTO',
      errorCodePresent: true,
      ignoreErrorCodes: ['0', 'OK'],
      nonBlockingEventTypes: ['FRAUD_MANUAL_REVIEW'],
      lifecycleCancelEvents: ['ORDER_CANCELLED', 'LINE_CANCELLED'],
      failureEventSuffixes: ['_FAILED', '_TIMEOUT'],
      explicitFailureEvents: ['CARRIER_HARD_STOP'],
      bypassNoiseFilterForFailures: true,
      customPolicyMeta: { owner: 'sre' },
    };

    const parsed = parseFailureDetection(stored);
    const saved = serializeFailureDetection(parsed);

    expect(saved.mode).toBe('AUTO');
    expect(saved.errorCodePresent).toBe(true);
    expect(saved.ignoreErrorCodes).toEqual(['0', 'OK']);
    expect(saved.nonBlockingEventTypes).toEqual(['FRAUD_MANUAL_REVIEW']);
    expect(saved.lifecycleCancelEvents).toEqual(['ORDER_CANCELLED', 'LINE_CANCELLED']);
    expect(saved.failureEventSuffixes).toEqual(['_FAILED', '_TIMEOUT']);
    expect(saved.explicitFailureEvents).toEqual(['CARRIER_HARD_STOP']);
    expect(saved.bypassNoiseFilterForFailures).toBe(true);
    expect(saved.customPolicyMeta).toEqual({ owner: 'sre' });
    expect(saved).not.toHaveProperty('extra');
  });

  it('preserves legacy milestone failTriggers and falloutAttachable losslessly when loading templates', () => {
    const legacyTemplate = {
      templateId: 'TMPL_PAYMENT_AUTH',
      defaultDisplayName: 'Payment Authorization',
      domain: 'PAYMENT',
      definition: {
        falloutAttachable: true,
        startTriggers: [
          { sourceTopic: 'domain.payment.events', predicate: { path: '$.eventType', op: 'EQ', value: 'PAYMENT_AUTH_STARTED' } },
        ],
        completeTriggers: [
          { sourceTopic: 'domain.payment.events', predicate: { path: '$.eventType', op: 'EQ', value: 'PAYMENT_AUTH_CAPTURED' } },
        ],
        failTriggers: [
          { sourceTopic: 'domain.payment.events', predicate: { path: '$.eventType', op: 'EQ', value: 'PAYMENT_AUTH_DECLINED' } },
        ],
      },
    } as unknown as MilestoneTemplateRecord;

    const node = buildNodeFromTemplate(legacyTemplate, 'S3');
    expect(node.falloutAttachable).toBe(true);
    expect(node.failTriggers).toHaveLength(1);
    expect(node.failTriggers[0].predicate?.value).toBe('PAYMENT_AUTH_DECLINED');
  });
});
