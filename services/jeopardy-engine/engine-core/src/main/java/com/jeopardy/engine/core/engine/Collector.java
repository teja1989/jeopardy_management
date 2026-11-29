package com.jeopardy.engine.core.engine;

/** Receives what the engine emits for one input. Same shape the engine used under Flink, minus the framework. */
public interface Collector<T> {
    void collect(T value);

    default void close() {
    }
}
