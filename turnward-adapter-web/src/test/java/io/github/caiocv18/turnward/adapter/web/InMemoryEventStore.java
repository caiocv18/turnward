package io.github.caiocv18.turnward.adapter.web;

import io.github.caiocv18.turnward.application.eventstore.ConcurrencyConflictException;
import io.github.caiocv18.turnward.application.eventstore.RecordedEvent;
import io.github.caiocv18.turnward.application.port.EventStore;
import io.github.caiocv18.turnward.domain.TurnId;
import io.github.caiocv18.turnward.domain.turn.Turn;
import io.github.caiocv18.turnward.domain.turn.TurnEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The port's contract without a database: versions from 1 with no gaps and a conflict at the wrong version, which is
 * what makes {@code StartTurn} idempotent. It can also be taken down, to stand for a database that is not there.
 */
public final class InMemoryEventStore implements EventStore {

    public static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");

    // Linked, because openTurns answers in the order the turns started.
    private final Map<TurnId, List<RecordedEvent>> streams = new LinkedHashMap<>();
    private boolean down;
    private boolean unreadable;

    public synchronized void reset() {
        streams.clear();
        down = false;
        unreadable = false;
    }

    /** Reads fail the way {@code EventTypeRegistry} fails on a type this build does not know. */
    public synchronized void holdAnUnknownEventType() {
        unreadable = true;
    }

    public synchronized void takeDown() {
        down = true;
    }

    public synchronized int eventCount() {
        return streams.values().stream().mapToInt(List::size).sum();
    }

    @Override
    public synchronized void append(TurnId streamId, String tenantId, long expectedVersion, List<TurnEvent> events) {
        failIfDown();
        List<RecordedEvent> stream = streams.computeIfAbsent(streamId, id -> new ArrayList<>());
        if (stream.size() != expectedVersion) {
            throw new ConcurrencyConflictException(streamId, expectedVersion, "stream is at " + stream.size());
        }
        events.forEach(event -> stream.add(new RecordedEvent(UUID.randomUUID(), stream.size() + 1L, NOW, event)));
    }

    @Override
    public synchronized List<RecordedEvent> load(TurnId streamId) {
        failIfDown();
        if (unreadable) {
            throw new IllegalArgumentException("unknown event type TurnFromTheFuture");
        }
        return List.copyOf(streams.getOrDefault(streamId, List.of()));
    }

    @Override
    public synchronized List<TurnId> openTurns() {
        failIfDown();
        return streams.entrySet().stream()
                .filter(stream -> !Turn.fold(stream.getValue().stream().map(RecordedEvent::event).toList())
                        .status().isTerminal())
                .map(Map.Entry::getKey)
                .toList();
    }

    private void failIfDown() {
        if (down) {
            throw new IllegalStateException("connection refused");
        }
    }
}
