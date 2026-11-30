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

    /** {@link #ofEntity(String, Collection, boolean)} for an order that has not missed an SLA. */
    public static String ofEntity(String entityStatus, Collection<String> milestoneHealth) {
        return ofEntity(entityStatus, milestoneHealth, false);
    }

    /**
     * An order or item: COMPLETED or SKIPPED (cancelled) when closed. While it is still running: BREACHED if any
     * milestone is past its breach deadline now <b>or missed it earlier</b> ({@code slaMissed}: completed late); a
     * missed SLA cannot be un-missed, so the order stays "in progress, SLA breached" until it closes, and the same
     * order counts as missed in SLA attainment. Otherwise the worst open milestone: AT_RISK, then ON_TRACK. At risk
     * is a warning about time left, so it is not sticky: once that step finishes on time the order is back on track.
     * NOT_STARTED when no milestone has started. A fallout never changes it.
     */
    public static String ofEntity(String entityStatus, Collection<String> milestoneHealth, boolean slaMissed) {
        if ("COMPLETED".equals(entityStatus)) {
            return COMPLETED;
        }
        if ("CANCELLED".equals(entityStatus)) {
            return SKIPPED;
        }
        if (slaMissed) {
            return BREACHED;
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

    /** One record of an order (the order itself or an item) as stored on its view. */
    public record Part(String health, boolean open, boolean breachedLate) {
    }

    /**
     * The customer order as a whole, from all its records (004/FR-049, 005/FR-082): the one value the Overview tiles
     * count and the Orders filters match, so a tile and the list it opens always agree. While anything is open: BREACHED
     * if an open record is breached or any record finished a step late; else AT_RISK, ON_TRACK, or NOT_STARTED when
     * nothing has started. When everything is closed: COMPLETED if anything completed, else SKIPPED.
     */
    public static String ofOrder(Collection<Part> parts) {
        boolean anyOpen = false;
        boolean missed = false;
        boolean anyCompleted = false;
        int worst = 0; // 3 breached, 2 at risk, 1 on track
        for (Part p : parts) {
            missed |= p.breachedLate();
            anyCompleted |= COMPLETED.equals(p.health());
            if (!p.open()) {
                continue;
            }
            anyOpen = true;
            int r = BREACHED.equals(p.health()) ? 3 : AT_RISK.equals(p.health()) ? 2 : ON_TRACK.equals(p.health()) ? 1 : 0;
            worst = Math.max(worst, r);
        }
        if (!anyOpen) {
            return anyCompleted ? COMPLETED : SKIPPED;
        }
        if (missed || worst == 3) {
            return BREACHED;
        }
        return worst == 2 ? AT_RISK : worst == 1 ? ON_TRACK : NOT_STARTED;
    }

    private static boolean passed(Long deadlineMs, long clockMs) {
        return deadlineMs != null && deadlineMs > 0 && clockMs > 0 && deadlineMs <= clockMs;
    }
}
