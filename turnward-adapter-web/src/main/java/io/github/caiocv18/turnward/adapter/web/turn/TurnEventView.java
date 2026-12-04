package io.github.caiocv18.turnward.adapter.web.turn;

import io.github.caiocv18.turnward.application.eventstore.RecordedEvent;
import java.time.Instant;

/**
 * One event of a turn as the API shows it. The API owns this shape: the store's serializer belongs to the persistence
 * adapter and may change with the table, while a client reads this.
 *
 * @param type the event's simple name, for example {@code TurnStarted}
 * @param payload the event's own fields
 */
public record TurnEventView(String type, long version, Instant occurredAt, Object payload) {

    static TurnEventView of(RecordedEvent recorded) {
        return new TurnEventView(recorded.event().getClass().getSimpleName(), recorded.version(),
                recorded.occurredAt(), recorded.event());
    }
}
