package com.jeopardy.engineapp.consume;

import com.jeopardy.engine.store.ConfigStore;
import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Every published config bundle, oldest first (spec 004, FR-006). Engines fold them all in, so an entity pinned to an
 * old workflow version keeps working after newer publications. Shared by all consumer threads.
 *
 * <p>004/FR-052: a refresh reads only the publications inserted since the last one seen, plus an indexed count. If
 * the count does not add up (a publication was removed or inserted out of order), or once an hour, every publication
 * is re-read and compared by content; any difference starts a new {@link Snapshot#generation()}, and the engines
 * rebuild their workflow registry from scratch. Publications are insert-only by design, so this is a safety net.
 */
public final class Publications {

    private static final Logger LOG = LoggerFactory.getLogger(Publications.class);
    static final Duration FULL_CHECK_EVERY = Duration.ofHours(1);

    /** What the engines read: the publications and the generation they belong to, swapped together. */
    public record Snapshot(int generation, List<ConfigStore.Publication> all) {
    }

    private final ConfigStore config;
    private final LongSupplier clock;
    private volatile Snapshot snapshot = new Snapshot(0, List.of());
    private ObjectId lastId;
    private List<String> hashes = List.of();
    private long lastFullCheckMs;

    public Publications(ConfigStore config) {
        this(config, System::currentTimeMillis);
    }

    Publications(ConfigStore config, LongSupplier clock) {
        this.config = config;
        this.clock = clock;
        this.lastFullCheckMs = clock.getAsLong();
    }

    public synchronized void refresh() {
        Snapshot cur = snapshot;
        List<ConfigStore.Stored> fresh = config.after(lastId);
        long count = config.count();
        long now = clock.getAsLong();
        boolean countOff = count != cur.all().size() + fresh.size();
        boolean due = now - lastFullCheckMs >= FULL_CHECK_EVERY.toMillis();
        if (countOff || due) {
            fullCheck(cur, now, countOff);
            return;
        }
        if (fresh.isEmpty()) {
            return;
        }
        List<ConfigStore.Publication> all = new ArrayList<>(cur.all());
        List<String> h = new ArrayList<>(hashes);
        for (ConfigStore.Stored st : fresh) {
            all.add(st.publication());
            h.add(hash(st.publication()));
            lastId = st.id();
        }
        hashes = List.copyOf(h);
        snapshot = new Snapshot(cur.generation(), List.copyOf(all));
        LOG.info("Config publications: {} (latest v{})", all.size(), all.get(all.size() - 1).bundleVersion());
    }

    private void fullCheck(Snapshot cur, long now, boolean countOff) {
        lastFullCheckMs = now;
        List<ConfigStore.Stored> every = config.after(null);
        List<ConfigStore.Publication> all = new ArrayList<>(every.size());
        List<String> h = new ArrayList<>(every.size());
        for (ConfigStore.Stored st : every) {
            all.add(st.publication());
            h.add(hash(st.publication()));
        }
        lastId = every.isEmpty() ? null : every.get(every.size() - 1).id();
        boolean prefixUnchanged = h.size() >= hashes.size() && h.subList(0, hashes.size()).equals(hashes);
        int generation = prefixUnchanged ? cur.generation() : cur.generation() + 1;
        if (!prefixUnchanged) {
            LOG.warn("Config publications changed in place ({} -> {}): rebuilding the workflow registries{}",
                    hashes.size(), h.size(), countOff ? "" : " (hourly check)");
        } else if (h.size() != hashes.size()) {
            LOG.info("Config publications: {} (latest v{})", all.size(), all.get(all.size() - 1).bundleVersion());
        }
        hashes = List.copyOf(h);
        snapshot = new Snapshot(generation, List.copyOf(all));
    }

    public Snapshot snapshot() {
        return snapshot;
    }

    public List<ConfigStore.Publication> all() {
        return snapshot.all();
    }

    private static String hash(ConfigStore.Publication p) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(
                    (p.bundleVersion() + "\n" + (p.bundleJson() == null ? "" : p.bundleJson())).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
