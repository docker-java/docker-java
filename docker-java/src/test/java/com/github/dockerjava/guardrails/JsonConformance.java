package com.github.dockerjava.guardrails;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.dockerjava.guardrails.EngineApi.Kind;
import com.github.dockerjava.guardrails.EngineApi.Schema;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compares JSON that we produce with what the Engine API accepts.
 */
final class JsonConformance {

    private JsonConformance() {
    }

    static void check(String where, JsonNode json, Schema schema, Set<String> problems) {
        // Go turns null into the zero value, whatever the type is.
        if (json.isNull() || schema.kind() == Kind.ANY) {
            return;
        }
        if (!isKind(json, schema.kind())) {
            problems.add(where + " is a JSON " + json.getNodeType() + ", the Engine API wants " + schema.kind());
            return;
        }
        if (json.isArray()) {
            json.forEach(item -> check(where + "[]", item, schema.items(), problems));
        } else if (json.isObject()) {
            schema.requiredProperties().stream().filter(name -> !json.has(name))
                .forEach(name -> problems.add(where + "." + name + " is missing, but required in the Engine API"));
            Map<String, Schema> properties = schema.properties();
            json.fields().forEachRemaining(field -> {
                if (properties.containsKey(field.getKey())) {
                    check(where + "." + field.getKey(), field.getValue(), properties.get(field.getKey()), problems);
                } else if (schema.mapValues() != null) {
                    check(where + ".*", field.getValue(), schema.mapValues(), problems);
                } else if (!properties.isEmpty()) {
                    problems.add(where + "." + field.getKey() + " is not in the Engine API");
                }
            });
        } else {
            List<String> values = schema.enumValues();
            if (!values.isEmpty() && json.isTextual() && !Samples.TEXT.equals(json.asText()) && !values.contains(json.asText())) {
                problems.add(where + " does not accept \"" + json.asText() + "\"");
            }
        }
    }

    /**
     * Compares a query parameter, which is always a text, with what the Engine API accepts.
     */
    static void checkText(String where, String text, Schema schema, Set<String> problems) {
        Kind kind = schema.kind();
        if (kind == Kind.INTEGER || kind == Kind.INTEGER_32 ? !text.matches("-?\\d+")
            : kind == Kind.BOOLEAN && !text.matches("true|false|0|1")) {
            problems.add(where + " is \"" + text + "\", the Engine API wants " + kind);
        }
        List<String> values = schema.enumValues();
        if (!values.isEmpty() && !Samples.TEXT.equals(text) && !values.contains(text)) {
            problems.add(where + " does not accept \"" + text + "\"");
        }
    }

    private static boolean isKind(JsonNode json, Kind kind) {
        switch (kind) {
            case OBJECT:
                return json.isObject();
            case ARRAY:
                return json.isArray();
            case STRING:
                return json.isTextual();
            case BOOLEAN:
                return json.isBoolean();
            case INTEGER:
            case INTEGER_32:
                return json.isIntegralNumber();
            case NUMBER:
                return json.isNumber();
            default:
                return true;
        }
    }
}
