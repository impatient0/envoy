package com.impatient0.envoy.admin;

import com.impatient0.envoy.mission.LiveContactService;
import com.impatient0.envoy.state.LiveMonitorEventBus;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Per-{@code chat_id} snapshot-based SSE broadcaster with {@code ~100ms} per-chat coalescing and
 * configurable keepalive heartbeats (ADR 0010 §3).
 *
 * <p>Emits strictly three event names: {@code live_snapshot}, {@code messages_hint}, and
 * {@code heartbeat}.
 */
public class LiveMonitorSseHub implements LiveMonitorEventBus.Listener, AutoCloseable {

    public static final String EVENT_LIVE_SNAPSHOT = "live_snapshot";
    public static final String EVENT_MESSAGES_HINT = "messages_hint";
    public static final String EVENT_HEARTBEAT = "heartbeat";
    public static final Duration DEFAULT_COALESCE_WINDOW = Duration.ofMillis(100);

    private static final Logger log = LoggerFactory.getLogger(LiveMonitorSseHub.class);

    private final ObjectProvider<LiveContactService> liveContactServiceProvider;
    private final LiveContactService directLiveContactService;
    private final LiveMonitorEventBus eventBus;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final Duration coalesceWindow;
    private final Duration heartbeatInterval;
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEmitter>> subscribers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CoalesceState> coalesceStates = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler;

    public LiveMonitorSseHub(
            ObjectProvider<LiveContactService> liveContactServiceProvider,
            LiveMonitorEventBus eventBus,
            EnvoyAdminProperties properties,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                liveContactServiceProvider,
                null,
                eventBus,
                properties != null
                        ? properties.liveStreamHeartbeatInterval()
                        : EnvoyAdminProperties.DEFAULT_LIVE_STREAM_HEARTBEAT_INTERVAL,
                DEFAULT_COALESCE_WINDOW,
                jsonMapper,
                clock);
    }

    public LiveMonitorSseHub(
            LiveContactService liveContactService,
            Duration heartbeatInterval,
            Duration coalesceWindow,
            JsonMapper jsonMapper,
            Clock clock) {
        this(
                null,
                Objects.requireNonNull(liveContactService, "liveContactService must not be null"),
                null,
                heartbeatInterval,
                coalesceWindow,
                jsonMapper,
                clock);
    }

    private LiveMonitorSseHub(
            ObjectProvider<LiveContactService> liveContactServiceProvider,
            LiveContactService directLiveContactService,
            LiveMonitorEventBus eventBus,
            Duration heartbeatInterval,
            Duration coalesceWindow,
            JsonMapper jsonMapper,
            Clock clock) {
        this.liveContactServiceProvider = liveContactServiceProvider;
        this.directLiveContactService = directLiveContactService;
        this.eventBus = eventBus;
        this.heartbeatInterval = (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative())
                ? EnvoyAdminProperties.DEFAULT_LIVE_STREAM_HEARTBEAT_INTERVAL
                : heartbeatInterval;
        this.coalesceWindow = (coalesceWindow == null || coalesceWindow.isNegative())
                ? DEFAULT_COALESCE_WINDOW
                : coalesceWindow;
        this.jsonMapper = jsonMapper == null ? JsonMapper.builder().build() : jsonMapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "envoy-live-sse-hub");
            t.setDaemon(true);
            return t;
        });
        long heartbeatMs = Math.max(10L, this.heartbeatInterval.toMillis());
        this.scheduler.scheduleAtFixedRate(
                this::sendHeartbeatsSafely, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
        if (this.eventBus != null) {
            this.eventBus.addListener(this);
        }
    }

    /**
     * Subscribes a browser {@code EventSource} for {@code chatId}, immediately emitting an
     * authoritative initial {@code live_snapshot} (ADR 0010 §3).
     */
    public SseEmitter subscribe(long chatId) {
        if (chatId <= 0) {
            throw new IllegalArgumentException("chat_id must be a positive integer");
        }
        LiveContactService service = resolveLiveContactService();
        LiveContactService.ContactLiveSnapshot initial = service.getContactLive(chatId);

        SseEmitter emitter = new SseEmitter(0L);
        if (closed.get()) {
            emitter.complete();
            return emitter;
        }

        CopyOnWriteArrayList<SseEmitter> list =
                subscribers.computeIfAbsent(chatId, id -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> removeEmitter(chatId, emitter));
        emitter.onTimeout(() -> {
            removeEmitter(chatId, emitter);
            emitter.complete();
        });
        emitter.onError(err -> removeEmitter(chatId, emitter));

        if (!sendJsonEvent(chatId, emitter, EVENT_LIVE_SNAPSHOT, initial)) {
            removeEmitter(chatId, emitter);
        }
        return emitter;
    }

    @Override
    public void onSnapshotChanged(long chatId) {
        if (closed.get() || chatId <= 0 || !hasSubscribers(chatId)) {
            return;
        }
        scheduleCoalescedFlush(chatId, true, null);
    }

    @Override
    public void onMessagesHint(long chatId, long latestMsgId) {
        if (closed.get() || chatId <= 0 || latestMsgId <= 0 || !hasSubscribers(chatId)) {
            return;
        }
        scheduleCoalescedFlush(chatId, false, latestMsgId);
    }

    public int subscriberCount(long chatId) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(chatId);
        return list == null ? 0 : list.size();
    }

    public void emitHeartbeatNow() {
        sendHeartbeatsSafely();
    }

    public void completeAll() {
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : subscribers.entrySet()) {
            List<SseEmitter> copy = new ArrayList<>(entry.getValue());
            entry.getValue().clear();
            for (SseEmitter emitter : copy) {
                try {
                    emitter.complete();
                } catch (RuntimeException ignored) {
                    // Already completed.
                }
            }
        }
        subscribers.clear();
    }

    @PreDestroy
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            if (eventBus != null) {
                eventBus.removeListener(this);
            }
            completeAll();
            scheduler.shutdownNow();
        }
    }

    private void scheduleCoalescedFlush(long chatId, boolean snapshotDirty, Long latestMsgId) {
        CoalesceState state = coalesceStates.computeIfAbsent(chatId, id -> new CoalesceState());
        boolean scheduleNow = false;
        synchronized (state) {
            if (closed.get()) {
                return;
            }
            if (snapshotDirty) {
                state.snapshotDirty = true;
            }
            if (latestMsgId != null && latestMsgId > 0) {
                state.pendingLatestMsgId = state.pendingLatestMsgId == null
                        ? latestMsgId
                        : Math.max(state.pendingLatestMsgId, latestMsgId);
            }
            if (!state.flushScheduled) {
                state.flushScheduled = true;
                scheduleNow = true;
            }
        }
        if (scheduleNow) {
            long delayMs = Math.max(0L, coalesceWindow.toMillis());
            try {
                scheduler.schedule(() -> flushCoalesced(chatId), delayMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                // Hub is shutting down.
            }
        }
    }

    private void flushCoalesced(long chatId) {
        CoalesceState state = coalesceStates.get(chatId);
        if (state == null) {
            return;
        }
        boolean emitSnapshot;
        Long latestMsgId;
        synchronized (state) {
            emitSnapshot = state.snapshotDirty;
            latestMsgId = state.pendingLatestMsgId;
            state.snapshotDirty = false;
            state.pendingLatestMsgId = null;
            state.flushScheduled = false;
        }
        if (closed.get() || !hasSubscribers(chatId)) {
            return;
        }
        if (latestMsgId != null) {
            broadcastJsonEvent(chatId, EVENT_MESSAGES_HINT, Map.of("latest_msg_id", latestMsgId));
        }
        if (emitSnapshot && hasSubscribers(chatId)) {
            try {
                LiveContactService service = resolveLiveContactService();
                LiveContactService.ContactLiveSnapshot snapshot = service.getContactLiveSnapshotCached(chatId);
                if (snapshot == null) {
                    snapshot = service.getContactLive(chatId);
                }
                if (snapshot != null) {
                    broadcastJsonEvent(chatId, EVENT_LIVE_SNAPSHOT, snapshot);
                }
            } catch (RuntimeException ex) {
                log.warn("Failed to build coalesced SSE live_snapshot for chat_id={}", chatId, ex);
            }
        }
    }

    private void sendHeartbeatsSafely() {
        if (closed.get() || subscribers.isEmpty()) {
            return;
        }
        Map<String, String> payload = Map.of("timestamp", clock.instant().toString());
        for (Long chatId : new ArrayList<>(subscribers.keySet())) {
            if (closed.get()) {
                return;
            }
            broadcastJsonEvent(chatId, EVENT_HEARTBEAT, payload);
        }
    }

    private void broadcastJsonEvent(long chatId, String eventName, Object payload) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(chatId);
        if (list == null || list.isEmpty()) {
            return;
        }
        String json;
        try {
            json = jsonMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            log.warn("Failed to serialize SSE event {} for chat_id={}", eventName, chatId, ex);
            return;
        }
        for (SseEmitter emitter : list) {
            if (!sendRawJsonEvent(chatId, emitter, eventName, json)) {
                removeEmitter(chatId, emitter);
            }
        }
    }

    private boolean sendJsonEvent(long chatId, SseEmitter emitter, String eventName, Object payload) {
        try {
            String json = jsonMapper.writeValueAsString(payload);
            return sendRawJsonEvent(chatId, emitter, eventName, json);
        } catch (JacksonException ex) {
            log.warn("Failed to serialize SSE event {} for chat_id={}", eventName, chatId, ex);
            return false;
        }
    }

    private boolean sendRawJsonEvent(long chatId, SseEmitter emitter, String eventName, String json) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(json));
            return true;
        } catch (IOException | IllegalStateException ex) {
            log.debug("Closing disconnected SSE subscriber for chat_id={} on {}: {}", chatId, eventName, ex.getMessage());
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // Already completed.
            }
            return false;
        }
    }

    private boolean hasSubscribers(long chatId) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(chatId);
        return list != null && !list.isEmpty();
    }

    private void removeEmitter(long chatId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(chatId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                subscribers.remove(chatId, list);
            }
        }
    }

    private LiveContactService resolveLiveContactService() {
        if (directLiveContactService != null) {
            return directLiveContactService;
        }
        LiveContactService service = liveContactServiceProvider != null
                ? liveContactServiceProvider.getIfAvailable()
                : null;
        if (service == null) {
            throw new IllegalStateException("LiveContactService is not available");
        }
        return service;
    }

    private static final class CoalesceState {
        boolean snapshotDirty;
        Long pendingLatestMsgId;
        boolean flushScheduled;
    }
}
