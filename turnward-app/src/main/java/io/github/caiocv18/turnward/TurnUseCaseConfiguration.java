package io.github.caiocv18.turnward;

import io.github.caiocv18.turnward.application.port.EventStore;
import io.github.caiocv18.turnward.application.turn.StartTurn;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the use cases on the ports the adapters provide. The application module knows no Spring, so its classes
 * become beans here, the only module that sees every adapter.
 */
@Configuration(proxyBeanMethods = false)
class TurnUseCaseConfiguration {

    @Bean
    StartTurn startTurn(EventStore eventStore) {
        return new StartTurn(eventStore);
    }
}
