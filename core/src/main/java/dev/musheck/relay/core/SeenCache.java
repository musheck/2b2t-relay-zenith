package dev.musheck.relay.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Remembers processed message ids so a relay cannot replay old messages, also across restarts. */
public final class SeenCache {
    static final long KEEP_MS = 8L * 86_400_000L;
    static final int MAX_ENTRIES = 20_000;

    /** b64(message id) → sender timestamp */
    public Map<String, Long> ids = new HashMap<>();
    /** Messages with a timestamp at or below this are refused (their ids may have been forgotten). */
    public long floor;

    /**
     * When the history is lost, messages up to this much older than "now" are still accepted, so a
     * sender whose clock is slightly behind is not refused.
     */
    static final long LOST_HISTORY_SLACK_MS = 2L * 60_000L;

    public enum Result { NEW, DUPLICATE, TOO_OLD }

    /**
     * The cache to use when the saved history of an existing device is missing or damaged: old
     * messages could be replays we no longer recognise, so everything sent before now is refused.
     */
    public static SeenCache afterLostHistory(long nowMs) {
        SeenCache c = new SeenCache();
        c.floor = nowMs - LOST_HISTORY_SLACK_MS;
        return c;
    }


    public synchronized Result insert(byte[] id, long sentMs, long nowMs) {
        if (sentMs <= floor) return Result.TOO_OLD;
        String key = Codec.b64(id);
        if (ids.containsKey(key)) return Result.DUPLICATE;
        ids.put(key, sentMs);
        if (ids.size() > MAX_ENTRIES || ids.size() % 512 == 0) prune(nowMs);
        return Result.NEW;
    }

    private void prune(long nowMs) {
        long cutoff = nowMs - KEEP_MS;
        ids.values().removeIf(t -> t <= cutoff);
        floor = Math.max(floor, cutoff);
        if (ids.size() > MAX_ENTRIES) {
            List<Long> times = new ArrayList<>(ids.values());
            times.sort(null);
            long dropThrough = times.get(ids.size() - MAX_ENTRIES * 3 / 4);
            ids.values().removeIf(t -> t <= dropThrough);
            floor = Math.max(floor, dropThrough);
        }
    }
}
