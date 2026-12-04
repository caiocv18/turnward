package io.github.caiocv18.turnward.adapter.web;

import io.github.caiocv18.turnward.application.port.EventStore;
import io.github.caiocv18.turnward.application.turn.StartTurn;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * The configuration {@code @WebMvcTest} looks for: the web adapter has no application of its own. The slice brings
 * the MVC infrastructure; each test imports the controllers it exercises.
 */
@SpringBootConfiguration(proxyBeanMethods = false)
public class WebTestApplication {

    @Bean
    InMemoryEventStore eventStore() {
        return new InMemoryEventStore();
    }

    @Bean
    StartTurn startTurn(EventStore eventStore) {
        return new StartTurn(eventStore);
    }
}
