package io.github.caiocv18.turnward.worker;

import io.github.caiocv18.turnward.application.port.EventStore;
import io.github.caiocv18.turnward.application.port.LlmPort;
import io.github.caiocv18.turnward.application.port.ToolPort;
import io.github.caiocv18.turnward.application.tool.ToolCatalog;
import io.github.caiocv18.turnward.application.tool.ToolFailedException;
import io.github.caiocv18.turnward.application.turn.AdvanceTurn;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;

/** Wires what only the worker role runs. The api role has no model, so none of this could start there. */
@Configuration(proxyBeanMethods = false)
@Profile("worker")
@EnableConfigurationProperties(WorkerProperties.class)
class WorkerConfiguration {

    /** Empty until the worker reaches the MCP tools: the model is offered none. */
    @Bean
    ToolCatalog toolCatalog() {
        return new ToolCatalog(List.of());
    }

    /**
     * Stands where the MCP client will be. A tool the model made up waits for a human like any unknown one, so a call
     * gets here only after an approval, and it certainly did not take effect.
     */
    @Bean
    ToolPort toolPort() {
        return invocation -> {
            throw new ToolFailedException("this worker has no tools: %s did not run".formatted(invocation.tool()));
        };
    }

    @Bean
    AdvanceTurn advanceTurn(EventStore eventStore, LlmPort llm, ToolPort tools, ToolCatalog catalog,
            @Value("classpath:prompts/incident.txt") Resource systemPrompt) throws IOException {
        return new AdvanceTurn(eventStore, llm, tools, catalog,
                systemPrompt.getContentAsString(StandardCharsets.UTF_8));
    }

    @Bean
    TurnPoller turnPoller(EventStore eventStore, AdvanceTurn advanceTurn, WorkerProperties settings,
            ObjectProvider<Clock> clock) {
        return new TurnPoller(eventStore::openTurns, advanceTurn::run, settings,
                clock.getIfAvailable(Clock::systemUTC));
    }
}
