package com.jeopardy.processor.pipeline;

import com.jeopardy.processor.archive.RawBatch;

/** Where the journey path hands raw rows; must never block (spec 003, FR-020). */
public interface ArchiveSink {

    /** @return false when the batch was dropped (queue full or ClickHouse unavailable); the gap is healed later */
    boolean offer(RawBatch batch);

    ArchiveSink NONE = batch -> false;
}
