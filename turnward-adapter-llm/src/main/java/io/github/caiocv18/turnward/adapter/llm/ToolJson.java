package io.github.caiocv18.turnward.adapter.llm;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The two JSON shapes of a tool call: the schema of its parameters and the arguments the model gives. The domain
 * knows only strings, so a schema declares only strings and an argument of any other type is read as its text.
 */
final class ToolJson {

    // Decimals keep what the model wrote: 0.50 must not come back as 0.5.
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private ToolJson() {
    }

    static String schema(List<String> parameters) {
        ObjectNode schema = JSON.createObjectNode().put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        parameters.forEach(parameter -> properties.putObject(parameter).put("type", "string"));
        parameters.forEach(schema.putArray("required")::add);
        return JSON.writeValueAsString(schema);
    }

    static String write(Map<String, String> args) {
        return JSON.writeValueAsString(args);
    }

    /**
     * @throws RuntimeException when the arguments are not a JSON object; the model call then counts as failed, and
     *     the next one may get them right
     */
    static Map<String, String> readArgs(String tool, String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return Map.of();
        }
        JsonNode parsed = JSON.readTree(arguments);
        if (!parsed.isObject()) {
            throw new IllegalArgumentException("the arguments of %s are not a JSON object".formatted(tool));
        }
        Map<String, String> args = new HashMap<>();
        parsed.properties().forEach(argument -> {
            if (!argument.getValue().isNull()) {
                args.put(argument.getKey(), textOf(argument.getValue()));
            }
        });
        return args;
    }

    private static String textOf(JsonNode value) {
        return value.isValueNode() ? value.asString() : JSON.writeValueAsString(value);
    }
}
