package io.github.caiocv18.turnward.adapter.llm;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** Carries a tool's definition to the model. It has no way to run it: only the decider may (ADR-0011). */
final class SeenOnlyTool implements ToolCallback {

    private final ToolDefinition definition;

    SeenOnlyTool(String name, String description, String inputSchema) {
        this.definition = ToolDefinition.builder()
                .name(name)
                .description(description)
                .inputSchema(inputSchema)
                .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String toolInput) {
        throw new UnsupportedOperationException(
                "%s runs only when the decider says so, never from inside the model call".formatted(definition.name()));
    }
}
