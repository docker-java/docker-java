package com.github.dockerjava.guardrails;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * See {@code engine-api/README.md} in the test resources for the specification and update instructions.
 */
@SuppressWarnings("unchecked")
final class EngineApi {

    private static final EngineApi INSTANCE = new EngineApi();

    private final Map<String, Object> spec;

    private EngineApi() {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(10 * 1024 * 1024);
        options.setMaxAliasesForCollections(1000);
        try (InputStream in = EngineApi.class.getResourceAsStream("/engine-api/engine-api.yaml")) {
            spec = new Yaml(options).load(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        if (!String.valueOf(spec.get("openapi")).startsWith("3.")) {
            throw new IllegalStateException("Expected an OpenAPI 3 document, which Docker publishes since API version 1.57");
        }
    }

    static EngineApi get() {
        return INSTANCE;
    }

    /**
     * @param path request path without API version and query string
     * @return the operation, or null when the Engine API has no such endpoint
     */
    Operation findOperation(String method, String path) {
        Operation best = null;
        for (Map.Entry<String, Object> entry : map(spec.get("paths")).entrySet()) {
            Map<String, Object> operation = map(map(entry.getValue()).get(method.toLowerCase()));
            // Image names contain slashes, every other path parameter is a single segment.
            String regex = entry.getKey()
                .replaceAll("(/images/|/distribution/)\\{name}", "$1.+")
                .replaceAll("\\{[^}]+}", "[^/]+");
            if (operation.isEmpty() || !Pattern.matches(regex, path)) {
                continue;
            }
            // "/images/json" also matches "/images/{name}": the template with fewer parameters is the one meant.
            if (best == null || parameterCount(entry.getKey()) < parameterCount(best.path)) {
                best = new Operation(method, entry.getKey(), operation);
            }
        }
        return best;
    }

    Schema schema(String name) {
        return new Schema(map(map(map(spec.get("components")).get("schemas")).get(name)));
    }

    private static int parameterCount(String template) {
        return template.length() - template.replace("{", "").length();
    }

    private static Map<String, Object> map(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Collections.<String, Object>emptyMap();
    }

    private static List<Object> list(Object value) {
        return value instanceof List ? (List<Object>) value : Collections.emptyList();
    }

    final class Operation {
        final String method;
        final String path;
        private final Map<String, Object> node;

        private Operation(String method, String path, Map<String, Object> node) {
            this.method = method;
            this.path = path;
            this.node = node;
        }

        Set<String> queryParameters() {
            return queryParameters(false);
        }

        Set<String> requiredQueryParameters() {
            return queryParameters(true);
        }

        private Set<String> queryParameters(boolean onlyRequired) {
            Set<String> names = new TreeSet<>();
            for (Object parameter : list(node.get("parameters"))) {
                Map<String, Object> resolved = resolve(map(parameter));
                if ("query".equals(resolved.get("in")) && (!onlyRequired || Boolean.TRUE.equals(resolved.get("required")))) {
                    names.add((String) resolved.get("name"));
                }
            }
            return names;
        }

        /**
         * @return the value that the daemon assumes when the query parameter is not sent, null when that is unknown
         */
        String defaultValue(String queryParameter) {
            Object value = queryParameterSchema(queryParameter).first("default");
            return value == null ? null : String.valueOf(value);
        }

        boolean isRepeatable(String queryParameter) {
            // The type of "t" is a string, only its description says that there can be several.
            return queryParameterSchema(queryParameter).kind() == Kind.ARRAY
                || String.valueOf(queryParameter(queryParameter).get("description")).contains("several `" + queryParameter + "` parameters");
        }

        Schema queryParameterSchema(String name) {
            return new Schema(map(queryParameter(name).get("schema")));
        }

        private Map<String, Object> queryParameter(String name) {
            for (Object parameter : list(node.get("parameters"))) {
                Map<String, Object> resolved = resolve(map(parameter));
                if ("query".equals(resolved.get("in")) && name.equals(resolved.get("name"))) {
                    return resolved;
                }
            }
            throw new IllegalArgumentException(this + " has no query parameter " + name);
        }

        /**
         * @return whether there can be a body, which is not necessarily JSON
         */
        boolean hasRequestBody() {
            return node.containsKey("requestBody");
        }

        boolean needsRequestBody() {
            return Boolean.TRUE.equals(resolve(map(node.get("requestBody"))).get("required"));
        }

        /**
         * @return null when there is no JSON body
         */
        Schema requestBody() {
            return content(resolve(map(node.get("requestBody"))));
        }

        /**
         * @return the body of the first successful response that has one
         */
        Schema responseBody() {
            for (Map.Entry<?, Object> response : ((Map<?, Object>) (Map<?, ?>) map(node.get("responses"))).entrySet()) {
                Map<String, Object> resolved = resolve(map(response.getValue()));
                Schema schema = content(resolved);
                if (String.valueOf(response.getKey()).startsWith("2") && schema != null) {
                    return schema;
                }
            }
            return null;
        }

        private Schema content(Map<String, Object> body) {
            for (Map.Entry<String, Object> mediaType : map(body.get("content")).entrySet()) {
                if (mediaType.getKey().contains("json")) {
                    return new Schema(map(map(mediaType.getValue()).get("schema")));
                }
            }
            return null;
        }

        @Override
        public String toString() {
            return method + " " + path;
        }
    }

    private Map<String, Object> resolve(Map<String, Object> node) {
        Object ref = node.get("$ref");
        if (ref == null) {
            return node;
        }
        Object target = spec;
        for (String step : ((String) ref).substring(2).split("/")) {
            target = map(target).get(step);
        }
        return resolve(map(target));
    }

    enum Kind { OBJECT, ARRAY, STRING, BOOLEAN, INTEGER, INTEGER_32, NUMBER, ANY }

    /**
     * A type in the specification, with references and "allOf" already merged.
     */
    final class Schema {
        private final Map<String, Object> node;
        private final List<Map<String, Object>> parts = new ArrayList<>();

        private Schema(Map<String, Object> node) {
            this.node = resolve(node);
            collectParts(this.node);
        }

        private void collectParts(Map<String, Object> part) {
            parts.add(part);
            for (Object nested : list(part.get("allOf"))) {
                collectParts(resolve(map(nested)));
            }
        }

        private Object first(String key) {
            return parts.stream().map(part -> part.get(key)).filter(value -> value != null).findFirst().orElse(null);
        }

        Kind kind() {
            Object type = first("type");
            if (type == null) {
                return properties().isEmpty() ? Kind.ANY : Kind.OBJECT;
            }
            switch ((String) type) {
                case "object":
                    return Kind.OBJECT;
                case "array":
                    return Kind.ARRAY;
                case "string":
                    return Kind.STRING;
                case "boolean":
                    return Kind.BOOLEAN;
                case "number":
                    return Kind.NUMBER;
                case "integer":
                    Object format = first("format");
                    Object maximum = first("maximum");
                    return format != null && String.valueOf(format).matches("u?int(8|16)|int32")
                        || maximum != null && ((Number) maximum).longValue() <= Integer.MAX_VALUE
                        ? Kind.INTEGER_32
                        : Kind.INTEGER;
                default:
                    throw new IllegalStateException("Unknown type " + type);
            }
        }

        /**
         * @return the largest valid number, which for integers without a limit is one that needs 64 bits
         */
        long largestInteger() {
            Object maximum = first("maximum");
            if (maximum != null) {
                return ((Number) maximum).longValue();
            }
            Matcher format = Pattern.compile("(u?)int(8|16|32)").matcher(String.valueOf(first("format")));
            if (!format.matches()) {
                return Integer.MAX_VALUE + 1L;
            }
            int bits = Integer.parseInt(format.group(2)) - (format.group(1).isEmpty() ? 1 : 0);
            return (1L << bits) - 1;
        }

        Map<String, Schema> properties() {
            Map<String, Schema> properties = new LinkedHashMap<>();
            for (Map<String, Object> part : parts) {
                map(part.get("properties")).forEach((name, value) -> properties.put(name, new Schema(map(value))));
            }
            return properties;
        }

        Set<String> requiredProperties() {
            Set<String> required = new TreeSet<>();
            parts.forEach(part -> list(part.get("required")).forEach(name -> required.add((String) name)));
            return required;
        }

        Schema items() {
            return new Schema(map(first("items")));
        }

        /**
         * @return the type of the values when this is a map with free-form keys, otherwise null
         */
        Schema mapValues() {
            Object values = first("additionalProperties");
            return values instanceof Map ? new Schema(map(values)) : null;
        }

        List<String> enumValues() {
            List<String> values = new ArrayList<>();
            list(first("enum")).forEach(value -> values.add(String.valueOf(value)));
            return values;
        }

        /**
         * Identifies the underlying definition, so that recursive types can be walked.
         */
        Object identity() {
            return System.identityHashCode(node);
        }
    }
}
