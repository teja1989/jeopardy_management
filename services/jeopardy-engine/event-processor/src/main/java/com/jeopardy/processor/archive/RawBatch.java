package com.jeopardy.processor.archive;

import java.util.List;

/**
 * The raw rows of one source partition from one journey-path batch. {@code fromOffset}..{@code toOffset} is the whole
 * range consumed, including records that produced no row (noise not archived), so progress moves over them too.
 */
public record RawBatch(String laneId, String topic, int partition, long fromOffset, long toOffset, List<RawRow> rows) {

    public String dedupToken() {
        return "live:" + topic + ":" + partition + ":" + fromOffset + "-" + toOffset;
    }
}
