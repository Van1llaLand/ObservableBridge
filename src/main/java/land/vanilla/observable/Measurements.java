package land.vanilla.observable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.World;
import ru.moonlightproject.dev.exoleaf.profiler.TickKind;
import ru.moonlightproject.dev.exoleaf.profiler.TickProfiler;

final class Measurements implements TickProfiler {
    private final Map<Thread, Collector> threads = new ConcurrentHashMap<>();
    private final int maxResultEntries;
    private final int maxTrackedEntries;
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile boolean accepting = true;
    private final AtomicInteger trackedRows = new AtomicInteger();
    private final AtomicBoolean trackingTruncated = new AtomicBoolean();
    private final Map<Thread, ThreadState> activeThreads;
    private final Map<TraceKey, TraceNode> traces;
    private final Set<TraceKey> trackedTraceKeys;
    private final TraceNode serverTraces;
    private final Thread samplerThread;

    Measurements(int maxResultEntries, int maxTrackedEntries, boolean sample, int traceInterval, int deviation) {
        this.maxResultEntries = maxResultEntries;
        this.maxTrackedEntries = maxTrackedEntries;
        if (sample) {
            this.activeThreads = new ConcurrentHashMap<>();
            this.traces = new ConcurrentHashMap<>();
            this.trackedTraceKeys = ConcurrentHashMap.newKeySet();
            this.serverTraces = new TraceNode();
            this.samplerThread = new Thread(() -> this.sample(traceInterval, deviation), "ObservableBridge-Sampler");
            this.samplerThread.setDaemon(true);
            this.samplerThread.start();
        } else {
            this.activeThreads = null;
            this.traces = null;
            this.trackedTraceKeys = null;
            this.serverTraces = null;
            this.samplerThread = null;
        }
    }

    @Override
    public void onTickStart(TickKind kind, World world, int x, int y, int z, String type, int entityId,
                            UUID entityUuid) {
        if (this.activeThreads == null || kind == TickKind.CHUNK || !this.enterCallback()) return;
        try {
            Thread thread = Thread.currentThread();
            ThreadState state = this.activeThreads.computeIfAbsent(thread, ignored -> new ThreadState());
            TraceKey key = new TraceKey(world.getKey().toString(), entityUuid == null ? x : 0,
                entityUuid == null ? y : 0, entityUuid == null ? z : 0, entityUuid);
            state.current = new Frame(key, state.current);
        } finally {
            this.inFlight.decrementAndGet();
        }
    }

    @Override
    public void onTickEnd(TickKind kind, World world, int x, int y, int z, String type, int entityId,
                          UUID entityUuid, long nanos) {
        if (kind == TickKind.CHUNK || !this.enterCallback()) return;
        try {
            if (this.activeThreads != null) {
                Thread thread = Thread.currentThread();
                ThreadState state = this.activeThreads.get(thread);
                if (state != null) {
                    Frame current = state.current;
                    state.current = current == null ? null : current.parent();
                    if (state.current == null) this.activeThreads.remove(thread, state);
                }
            }
            Thread thread = Thread.currentThread();
            Collector collector = this.threads.get(thread);
            if (collector == null) {
                collector = this.threads.computeIfAbsent(thread, ignored -> new Collector());
            }
            Key probe = collector.probe;
            probe.reset(world, x, y, z, entityUuid);
            Timing timing = collector.timings.get(probe);
            if (timing == null) {
                if (this.maxTrackedEntries > 0 && !this.reserveTrackedRow()) {
                    this.trackingTruncated.set(true);
                    return;
                }
                Key stored = new Key();
                stored.reset(world, x, y, z, entityUuid);
                timing = new Timing(world.getKey().toString());
                collector.timings.put(stored, timing);
            }
            timing.x = x;
            timing.y = y;
            timing.z = z;
            timing.entityId = entityId;
            timing.entityUuid = entityUuid;
            timing.type = type;
            timing.nanos += nanos;
            timing.calls++;
            if (this.trackedTraceKeys != null) {
                this.trackedTraceKeys.add(new TraceKey(timing.world, entityUuid == null ? x : 0,
                    entityUuid == null ? y : 0, entityUuid == null ? z : 0, entityUuid));
            }
        } finally {
            this.inFlight.decrementAndGet();
        }
    }

    /** Called only after the tick threads have finished and the registration has closed. */
    Snapshot snapshot() {
        this.stopSampling();
        Map<Key, Timing> combined = new HashMap<>();
        for (Collector collector : this.threads.values()) {
            for (var entry : collector.timings.entrySet()) {
                combined.merge(entry.getKey(), entry.getValue(), (first, second) -> {
                    second.nanos += first.nanos;
                    second.calls += first.calls;
                    return second;
                });
            }
        }
        Comparator<ObservableWire.Row> byTotalTime = Comparator.comparingLong(ObservableWire.Row::nanos);
        PriorityQueue<ObservableWire.Row> top = this.maxResultEntries == 0
            ? null
            : new PriorityQueue<>(Math.max(1, Math.min(1024, this.maxResultEntries)), byTotalTime);
        List<ObservableWire.Row> result = new ArrayList<>(
            top == null ? combined.size() : Math.min(combined.size(), this.maxResultEntries)
        );
        for (Timing timing : combined.values()) {
            TraceNode trace = this.traces == null ? null : this.traces.get(new TraceKey(timing.world,
                timing.entityUuid == null ? timing.x : 0, timing.entityUuid == null ? timing.y : 0,
                timing.entityUuid == null ? timing.z : 0, timing.entityUuid));
            ObservableWire.Row row = new ObservableWire.Row(timing.world, timing.x, timing.y, timing.z,
                timing.entityId, timing.type, timing.nanos, timing.calls,
                trace == null ? ObservableWire.Trace.empty() : trace.toTrace());
            if (top == null) {
                result.add(row);
            } else if (top.size() < this.maxResultEntries) {
                top.add(row);
            } else if (byTotalTime.compare(row, top.peek()) > 0) {
                top.poll();
                top.add(row);
            }
        }
        if (top != null) result.addAll(top);
        result.sort(byTotalTime.reversed());
        return new Snapshot(result, this.serverTraces == null ? ObservableWire.Trace.empty() : this.serverTraces.toTrace(),
            this.trackingTruncated.get(),
            this.maxResultEntries > 0 && combined.size() > this.maxResultEntries);
    }

    private boolean enterCallback() {
        this.inFlight.incrementAndGet();
        if (this.accepting) return true;
        this.inFlight.decrementAndGet();
        return false;
    }

    // ExoLeaf is allowed to omit an end callback after a registration closes.
    void stopCollecting() {
        this.accepting = false;
        this.requestSamplerStop();
    }

    void requestSamplerStop() {
        if (this.samplerThread != null) this.samplerThread.interrupt();
    }

    boolean awaitQuiescence(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (this.inFlight.get() != 0) {
            if (System.nanoTime() - deadline >= 0) return false;
            Thread.sleep(1L);
        }
        return true;
    }

    private void sample(int intervalMillis, int deviationMillis) {
        while (!Thread.currentThread().isInterrupted()) {
            for (Map.Entry<Thread, ThreadState> entry : this.activeThreads.entrySet()) {
                Frame frame = entry.getValue().current;
                if (frame == null) continue;
                StackTraceElement[] stack = entry.getKey().getStackTrace();
                if (stack.length == 0) continue;
                this.serverTraces.add(stack);
                if (this.trackedTraceKeys.contains(frame.key())) {
                    this.traces.computeIfAbsent(frame.key(), ignored -> new TraceNode()).add(stack);
                }
            }
            int jitter = deviationMillis == 0
                ? 0
                : ThreadLocalRandom.current().nextInt(-deviationMillis, deviationMillis + 1);
            try {
                Thread.sleep(Math.max(1, intervalMillis + jitter));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }
    }

    void stopSampling() {
        if (this.samplerThread == null || !this.samplerThread.isAlive()) return;
        this.samplerThread.interrupt();
        boolean interrupted = false;
        try {
            while (this.samplerThread.isAlive()) {
                try {
                    this.samplerThread.join();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                    this.samplerThread.interrupt();
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private boolean reserveTrackedRow() {
        while (true) {
            int current = this.trackedRows.get();
            if (current >= this.maxTrackedEntries) return false;
            if (this.trackedRows.compareAndSet(current, current + 1)) return true;
        }
    }

    record Snapshot(List<ObservableWire.Row> rows, ObservableWire.Trace traces, boolean trackingTruncated,
                    boolean resultTruncated) {}

    private static final class Collector {
        final Key probe = new Key();
        final Map<Key, Timing> timings = new HashMap<>();
    }

    private static final class ThreadState {
        volatile Frame current;
    }

    private record Frame(TraceKey key, Frame parent) {}

    private record TraceKey(String world, int x, int y, int z, UUID entity) {}

    private static final class TraceNode {
        String className = "";
        String methodName = "";
        int count;
        final Map<FrameKey, TraceNode> children = new HashMap<>();

        void add(StackTraceElement[] stack) {
            int serverLevel = -1;
            for (int i = stack.length - 1; i >= 0; i--) {
                if (stack[i].getClassName().endsWith(".ServerLevel")) {
                    serverLevel = i;
                    break;
                }
            }
            if (serverLevel < 0) return;
            this.count++;
            this.className = stack[serverLevel].getClassName();
            this.methodName = stack[serverLevel].getMethodName();
            TraceNode current = this;
            for (int i = serverLevel - 1; i >= 0; i--) {
                StackTraceElement frame = stack[i];
                FrameKey key = new FrameKey(frame.getClassName(), frame.getMethodName());
                current = current.children.computeIfAbsent(key, ignored -> new TraceNode());
                current.className = key.className();
                current.methodName = key.methodName();
                current.count++;
            }
        }

        ObservableWire.Trace toTrace() {
            List<Map.Entry<FrameKey, TraceNode>> sorted = new ArrayList<>(this.children.entrySet());
            sorted.sort(Comparator.<Map.Entry<FrameKey, TraceNode>>comparingInt(entry -> entry.getValue().count)
                .reversed().thenComparing(entry -> entry.getKey().className())
                .thenComparing(entry -> entry.getKey().methodName()));
            List<ObservableWire.Trace> children = new ArrayList<>(sorted.size());
            for (Map.Entry<FrameKey, TraceNode> entry : sorted) children.add(entry.getValue().toTrace());
            return new ObservableWire.Trace(this.className, this.methodName, children, this.count);
        }
    }

    private record FrameKey(String className, String methodName) {}

    private static final class Key {
        World world;
        UUID entity;
        int x;
        int y;
        int z;
        int hash;

        void reset(World world, int x, int y, int z, UUID entity) {
            this.world = world;
            this.entity = entity;
            this.x = x;
            this.y = y;
            this.z = z;
            this.hash = 31 * System.identityHashCode(world) + (entity == null ? (31 * x + y) * 31 + z : entity.hashCode());
        }

        @Override public int hashCode() {
            return this.hash;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Key key) || this.world != key.world) return false;
            if (this.entity != null) return this.entity.equals(key.entity);
            return key.entity == null && this.x == key.x && this.y == key.y && this.z == key.z;
        }
    }

    private static final class Timing {
        final String world;
        String type;
        int x;
        int y;
        int z;
        int entityId;
        UUID entityUuid;
        int calls;
        long nanos;

        Timing(String world) {
            this.world = world;
        }
    }
}
