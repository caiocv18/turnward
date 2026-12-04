package io.github.caiocv18.turnward.adapter.web.turn;

import io.github.caiocv18.turnward.application.eventstore.RecordedEvent;
import io.github.caiocv18.turnward.application.port.EventStore;
import io.github.caiocv18.turnward.domain.TurnId;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Reads a turn back as the events of its stream, in version order. */
@RestController
@ConditionalOnWebApplication
public class TurnEventsController {

    private final EventStore store;

    public TurnEventsController(EventStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /**
     * 404 when the stream is empty: {@link EventStore#load} answers an unknown turn with an empty list, and an empty
     * 200 would read as a turn that exists with nothing in it.
     */
    @GetMapping(path = "/turns/{id}/events", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> events(@PathVariable String id) {
        TurnId turnId;
        try {
            turnId = TurnId.of(id);
        } catch (IllegalArgumentException malformed) {
            // Only the parse maps to 400: the store throws IllegalArgumentException too (an event type this build
            // does not know), and that is the server's fault, so it falls through to a logged 5xx.
            ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "A turn id is a UUID.");
            problem.setTitle("Invalid turn id");
            return ResponseEntity.of(problem).build();
        }
        List<RecordedEvent> events = store.load(turnId);
        if (events.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(events.stream().map(TurnEventView::of).toList());
    }
}
