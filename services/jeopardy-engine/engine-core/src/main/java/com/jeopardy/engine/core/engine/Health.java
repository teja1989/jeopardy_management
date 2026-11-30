package com.jeopardy.engine.core.engine;

import java.util.Collection;

/**
 * 004/FR-049: the one health value users see for a milestone and an order. Four states plus two neutral ones:
 * ON_TRACK, AT_RISK, BREACHED, COMPLETED; NOT_STARTED (not begun) and SKIPPED (cancelled or skipped).
 *
 * <p>A fallout is <b>not</b> a health state. It is shown next to the health as its own badge, so a milestone in
 * fallout is still on track, at risk or breached according to its SLA.
 */
public final class Health {

    public static final String ON_TRACK = "ON_TRACK";
    public static final String AT_RISK = "AT_RISK";
    public static final String BREACHED = "BREACHED";
    public static final String COMPLETED = "COMPLETED";
    public static final String NOT_STARTED = "NOT_STARTED";
    public static final String SKIPPED = "SKIPPED";

    private Health() {
    }

    /**
     * @param clockMs the event time the entity has reached; a threshold already passed counts as at risk even when
     *                its timer was swallowed (state stored before {@code riskLevel} existed)
     */
    public static String of(EntityState.MilestoneState ms, long clockMs) {
        String st = ms.getStatus() == null ? "PENDING" : ms.getStatus();
        switch (st) {
            case "COMPLETED":
                return COMPLETED;
            case "CANCELLED":
            case "SKIPPED":
                return SKIPPED;
            default:
                break;
        }
        if (ms.isBreached() || "BREACHED".equals(st)) {
            return BREACHED;
        }
        if ("PENDING".equals(st)) {
            return NOT_STARTED;
        }
        boolean clockRuns = !"PAUSED".equals(st); // a paused milestone's deadlines move when it resumes
        if ("WARNING".equals(st) || "JEOPARDY".equals(st) || ms.getRiskLevel() != null
                || clockRuns && (passed(ms.getSlaWarningAtMs(), clockMs) || passed(ms.getSlaJeopardyAtMs(), clockMs))) {
            return AT_RISK;
        }
        return ON_TRACK; // IN_PROGRESS, PAUSED, IN_FALLOUT within its deadlines
    }

    /**
     * An order or item: COMPLETED or SKIPPED (cancelled) when closed; otherwise the worst of its open milestones
     * (BREACHED, then AT_RISK, then ON_TRACK). A milestone completed late does not make the running order breached:
     * it shows as Completed with a late note. NOT_STARTED when no milestone has started.
     */
    public static String ofEntity(String entityStatus, Collection<String> milestoneHealth) {
        if ("COMPLETED".equals(entityStatus)) {
            return COMPLETED;
        }
        if ("CANCELLED".equals(entityStatus)) {
            return SKIPPED;
        }
        boolean anyStarted = false;
        boolean atRisk = false;
        boolean onTrack = false;
        for (String h : milestoneHealth) {
            switch (h) {
                case BREACHED:
                    return BREACHED;
                case AT_RISK:
                    atRisk = true;
                    anyStarted = true;
                    break;
                case ON_TRACK:
                    onTrack = true;
                    anyStarted = true;
                    break;
                case COMPLETED:
                    anyStarted = true;
                    break;
                default:
                    break;
            }
        }
        if (atRisk) {
            return AT_RISK;
        }
        if (onTrack || anyStarted) {
            return ON_TRACK;
        }
        return NOT_STARTED;
    }

    private static boolean passed(Long deadlineMs, long clockMs) {
        return deadlineMs != null && deadlineMs > 0 && clockMs > 0 && deadlineMs <= clockMs;
    }
}
