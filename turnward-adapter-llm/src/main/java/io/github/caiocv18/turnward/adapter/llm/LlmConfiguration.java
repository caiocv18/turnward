package io.github.caiocv18.turnward.adapter.llm;

import io.github.caiocv18.turnward.application.port.LlmPort;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Puts the auto-configured {@link ChatModel} behind the port. The same property turns on both, so a role without a
 * model (the api) has neither.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "spring.ai.model.chat", havingValue = "ollama")
public class LlmConfiguration {

    @Bean
    LlmPort llmPort(ChatModel chatModel) {
        return new SpringAiLlm(chatModel);
    }
}
