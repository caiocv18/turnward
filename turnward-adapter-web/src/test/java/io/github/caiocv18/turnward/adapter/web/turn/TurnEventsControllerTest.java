package io.github.caiocv18.turnward.adapter.web.turn;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.caiocv18.turnward.adapter.web.InMemoryEventStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest
@Import(TurnEventsController.class)
class TurnEventsControllerTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private InMemoryEventStore store;

    @BeforeEach
    void emptyStore() {
        store.reset();
    }

    @Test
    void anUnknownTurnIsNotFoundRatherThanEmpty() throws Exception {
        mvc.perform(get("/turns/{id}/events", "00000000-0000-7000-8000-000000000000"))
                .andExpect(status().isNotFound());
    }

    @Test
    void anIdThatIsNotAUuidIsABadRequest() throws Exception {
        mvc.perform(get("/turns/{id}/events", "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Invalid turn id"));
    }

    /** A stream this build cannot read is the server's fault: not a 400, but an error the container makes a 500. */
    @Test
    void aStreamThatCannotBeReadIsNotBlamedOnTheId() {
        store.holdAnUnknownEventType();

        assertThatThrownBy(() -> mvc.perform(get("/turns/{id}/events", "00000000-0000-7000-8000-000000000000")))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("unknown event type TurnFromTheFuture");
    }
}
