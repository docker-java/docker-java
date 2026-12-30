package com.github.dockerjava.guardrails;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.core.Version;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.PackageVersion;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.DockerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.DockerObject;
import com.github.dockerjava.api.model.DockerObjectAccessor;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Link;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.RestartPolicy;
import com.github.dockerjava.api.model.SecretSpec;
import com.github.dockerjava.api.model.SwarmJoinTokens;
import com.github.dockerjava.api.model.VolumeRW;
import com.github.dockerjava.api.model.VolumesFrom;
import com.github.dockerjava.api.model.VolumesRW;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.guardrails.EngineApi.Kind;
import com.github.dockerjava.guardrails.EngineApi.Schema;
import com.google.common.primitives.Primitives;
import com.google.common.reflect.ClassPath;
import com.google.common.reflect.TypeToken;
import org.junit.Test;

import java.io.IOException;
import java.io.Serializable;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

/**
 * Checks all model classes, without having to know them one by one.
 */
public class ModelGuardrailTest {

    private static final ObjectMapper MAPPER = DockerClientConfig.getDefaultObjectMapper();

    /** Looks at the fields and not at the annotations, to see what the JSON leaves out. */
    private static final ObjectMapper FIELDS = new ObjectMapper()
        .disable(MapperFeature.USE_ANNOTATIONS)
        .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
        .setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
        .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY);

    private static final String UNKNOWN = "not-known-yet";

    /** Also fits where we turn the text into a date. */
    private static final String DATE = "2024-01-02T03:04:05Z";

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    /**
     * Catches misspelled JSON names, integers that are too small, enum constants that are missing and values of the wrong
     * shape, in everything that a daemon can send.
     */
    @Test
    public void everyResponseCanHoldWhatTheEngineApiDescribes() {
        assumeTrue("Older versions don't notice numbers that are too large for their field",
            // Versions of different artifacts are not compared by their numbers.
            PackageVersion.VERSION.compareTo(new Version(2, 9, 0, null,
                PackageVersion.VERSION.getGroupId(), PackageVersion.VERSION.getArtifactId())) >= 0);
        Set<String> problems = new TreeSet<>();
        Set<Object> visited = new HashSet<>();
        for (Commands command : Commands.all()) {
            RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(200, "{}");
            RecordingDockerHttpClient.Recorded request = Commands.send(command.create(httpClient), httpClient);
            EngineApi.Operation operation = EngineApi.get()
                .findOperation(request.method, request.path.substring(Commands.API_VERSION.length() + 2));
            if (operation == null || operation.responseBody() == null) {
                continue;
            }
            JavaType type = MAPPER.constructType(command.responseType());
            if (type.getRawClass().getName().startsWith("com.github.dockerjava.api") || type.isCollectionLikeType()) {
                compare(type, json -> MAPPER.convertValue(json, type), operation.responseBody(), problems, visited);
            }
        }
        Baseline.assertMatches("engine-api-responses", problems);
    }

    /**
     * Like {@code getPrimaryType}, which old versions of Jackson don't have.
     */
    private static JavaType typeOf(BeanPropertyDefinition property) {
        if (property.hasConstructorParameter()) {
            return property.getConstructorParameter().getType();
        }
        if (property.hasSetter()) {
            return property.getSetter().getParameterType(0);
        }
        return property.getAccessor() == null ? null : property.getAccessor().getType();
    }

    private static void compare(
        JavaType type, Function<JsonNode, Object> reader, Schema schema, Set<String> problems, Set<Object> visited
    ) {
        if (type.isContainerType()) {
            Schema content = schema.kind() == Kind.ARRAY ? schema.items() : schema.mapValues();
            if (content != null) {
                compare(type.getContentType(), json -> MAPPER.convertValue(json, type.getContentType()), content, problems, visited);
            }
            return;
        }
        // Some of our classes name keys that Docker leaves open, such as the counters of cgroups.
        Schema others = schema.properties().isEmpty() ? schema.mapValues() : null;
        if (schema.properties().isEmpty() && others == null || !isBean(type.getRawClass()) && !isInner(type.getRawClass())
            || !visited.add(Arrays.asList(type.getRawClass(), schema.identity()))) {
            return;
        }

        String owner = name(type.getRawClass());
        Map<String, Schema> expected = schema.properties();
        if (others != null) {
            properties(type).forEach(property -> expected.put(property.getName(), others));
        }
        ObjectNode mandatory = mandatoryProperties(reader, expected);
        for (BeanPropertyDefinition property : properties(type)) {
            Schema propertySchema = expected.get(property.getName());
            String where = owner + "." + property.getName();
            if (propertySchema == null) {
                problems.add(where + " is not in the Engine API");
                continue;
            }
            if (isText(typeOf(property), propertySchema)) {
                // Jackson would convert the value without complaining.
                problems.add(where + " is a text, the Engine API sends " + describe(propertySchema));
            }
            if (isFlag(typeOf(property), propertySchema)) {
                // Jackson would turn every number but 0 into true.
                problems.add(where + " is a boolean, the Engine API sends " + describe(propertySchema));
            }
            if (isWhole(typeOf(property), propertySchema)) {
                // Jackson would cut off the decimal places without complaining.
                problems.add(where + " is a whole number, the Engine API sends others too");
            }
            if (isRounded(typeOf(property), propertySchema)) {
                // Large numbers would silently change.
                problems.add(where + " is a floating-point number, the Engine API sends whole ones");
            }
            List<JsonNode> examples = examples(propertySchema, 0);
            if (isCapability(typeOf(property))) {
                // Not listed in the Engine API. Docker used to send them without the prefix.
                examples.add(JSON.arrayNode().add("CHOWN"));
                examples.add(JSON.arrayNode().add("CAP_CHOWN"));
            }
            examples.addAll(textForms(typeOf(property), propertySchema));
            if (typeOf(property) != null && typeOf(property).isMapLikeType() && propertySchema.mapValues() == null) {
                // The keys are known, but we don't have a class for it.
                propertySchema.properties().forEach((key, value) -> examples(value, 0)
                    .forEach(it -> examples.add(JSON.objectNode().set(key, it))));
            }
            for (JsonNode example : examples) {
                if (example.toString().contains(UNKNOWN) && !isEnum(typeOf(property))
                    || example.toString().contains(DATE) && isParsed(typeOf(property))) {
                    continue;
                }
                ObjectNode json = mandatory.deepCopy();
                json.set(property.getName(), example);
                try {
                    // What came from the daemon is often sent back, and logged as JSON.
                    MAPPER.writeValueAsString(reader.apply(json));
                } catch (IOException | RuntimeException e) {
                    problems.add(where + " cannot hold " + describe(example, propertySchema));
                }
            }
            JavaType propertyType = typeOf(property);
            if (propertyType != null) {
                // Inner classes can only be read as a part of the class around them.
                Function<JsonNode, Object> propertyReader = isInner(propertyType.getRawClass())
                    ? json -> reader.apply(JSON.objectNode().set(property.getName(), json))
                    : json -> MAPPER.convertValue(json, propertyType);
                compare(propertyType, propertyReader, propertySchema, problems, visited);
            }
        }
    }

    /**
     * @return only the properties that the class cannot be read without, usually none
     */
    private static ObjectNode mandatoryProperties(Function<JsonNode, Object> reader, Map<String, Schema> properties) {
        ObjectNode json = JSON.objectNode();
        try {
            reader.apply(json);
        } catch (RuntimeException e) {
            properties.forEach((name, schema) -> json.set(name, examples(schema, 0).get(1)));
            for (String name : properties.keySet()) {
                JsonNode example = json.remove(name);
                try {
                    reader.apply(json);
                } catch (RuntimeException needed) {
                    json.set(name, example);
                }
            }
        }
        return json;
    }

    private static boolean isParsed(JavaType type) {
        return type != null && (type.isContainerType() ? isParsed(type.getContentType())
            : type.getRawClass().getName().startsWith("com.github.dockerjava"));
    }

    /**
     * @return what our own class makes of itself, where the Engine API only says that it is a text or a list of texts
     */
    private static List<JsonNode> textForms(JavaType type, Schema schema) {
        if (type == null || isEnum(type) || !isParsed(type)) {
            return Collections.emptyList();
        }
        if (type.isContainerType()) {
            Schema content = schema.kind() == Kind.ARRAY ? schema.items() : schema.mapValues();
            return content == null ? Collections.emptyList() : textForms(type.getContentType(), content).stream()
                .map(it -> schema.kind() == Kind.ARRAY ? JSON.arrayNode().add(it) : JSON.objectNode().set("key", it))
                .collect(Collectors.toList());
        }
        boolean list = schema.kind() == Kind.ARRAY && schema.items().kind() == Kind.STRING;
        if (!list && schema.kind() != Kind.STRING) {
            return Collections.emptyList();
        }
        List<JsonNode> forms = Samples.candidates(type.getRawClass()).stream()
            .map(it -> (JsonNode) MAPPER.valueToTree(it))
            .filter(it -> list ? it.isArray() && it.size() > 0 && it.get(0).isTextual() : it.isTextual())
            .collect(Collectors.toList());
        if (forms.isEmpty()) {
            throw new IllegalStateException("Don't know a text for " + type + ", please teach ModelGuardrailTest");
        }
        return forms;
    }

    private static boolean isText(JavaType type, Schema schema) {
        if (type != null && type.isContainerType()) {
            Schema content = schema.kind() == Kind.ARRAY ? schema.items() : schema.mapValues();
            return content != null && isText(type.getContentType(), content);
        }
        return type != null && type.getRawClass() == String.class
            && Arrays.asList(Kind.INTEGER, Kind.INTEGER_32, Kind.NUMBER, Kind.BOOLEAN).contains(schema.kind());
    }

    private static boolean isFlag(JavaType type, Schema schema) {
        if (type != null && type.isContainerType()) {
            Schema content = schema.kind() == Kind.ARRAY ? schema.items() : schema.mapValues();
            return content != null && isFlag(type.getContentType(), content);
        }
        return type != null && Primitives.wrap(type.getRawClass()) == Boolean.class
            && Arrays.asList(Kind.INTEGER, Kind.INTEGER_32, Kind.NUMBER).contains(schema.kind());
    }

    private static boolean isWhole(JavaType type, Schema schema) {
        if (type != null && type.isContainerType()) {
            Schema content = schema.kind() == Kind.ARRAY ? schema.items() : schema.mapValues();
            return content != null && isWhole(type.getContentType(), content);
        }
        return type != null && schema.kind() == Kind.NUMBER
            && Arrays.asList(Integer.class, Long.class, Short.class, Byte.class, BigInteger.class)
                .contains(Primitives.wrap(type.getRawClass()));
    }

    private static boolean isRounded(JavaType type, Schema schema) {
        if (type != null && type.isContainerType()) {
            Schema content = schema.kind() == Kind.ARRAY ? schema.items() : schema.mapValues();
            return content != null && isRounded(type.getContentType(), content);
        }
        return type != null && Arrays.asList(Kind.INTEGER, Kind.INTEGER_32).contains(schema.kind())
            && Arrays.asList(Float.class, Double.class).contains(Primitives.wrap(type.getRawClass()));
    }

    private static String describe(Schema schema) {
        return schema.kind() == Kind.ARRAY || schema.kind() == Kind.OBJECT ? "other values" : schema.kind().toString();
    }

    private static boolean isCapability(JavaType type) {
        return type != null && type.isContainerType() && type.getContentType().getRawClass() == Capability.class;
    }

    private static boolean isEnum(JavaType type) {
        return type != null && (type.isEnumType() || type.isContainerType() && isEnum(type.getContentType()));
    }

    private static List<BeanPropertyDefinition> properties(JavaType type) {
        BeanDescription description = MAPPER.getDeserializationConfig().introspect(type);
        return description.findProperties().stream()
            .filter(property -> property.couldDeserialize() && !"rawValues".equals(property.getName()))
            .collect(Collectors.toList());
    }

    private static List<JsonNode> examples(Schema schema, int depth) {
        List<JsonNode> examples = new ArrayList<>();
        examples.add(JSON.nullNode());
        switch (schema.kind()) {
            case INTEGER:
            case INTEGER_32:
                examples.add(JSON.numberNode(schema.largestInteger()));
                break;
            case NUMBER:
                examples.add(JSON.numberNode(1.5));
                break;
            case BOOLEAN:
                examples.add(JSON.booleanNode(true));
                break;
            case STRING:
                schema.enumValues().forEach(value -> examples.add(JSON.textNode(value)));
                examples.add(JSON.textNode(UNKNOWN));
                if (schema.enumValues().isEmpty()) {
                    examples.add(JSON.textNode(DATE));
                }
                break;
            case ARRAY:
                examples.add(JSON.arrayNode());
                if (depth < 3) {
                    examples(schema.items(), depth + 1).stream().filter(it -> !it.isNull()).forEach(item -> {
                        ArrayNode array = JSON.arrayNode();
                        examples.add(array.add(item));
                    });
                }
                break;
            case OBJECT:
                examples.add(JSON.objectNode());
                if (schema.mapValues() != null && depth < 3) {
                    // Most keys are free-form, only port bindings need this format.
                    examples(schema.mapValues(), depth + 1).forEach(value ->
                        examples.add(JSON.objectNode().set("80/tcp", value)));
                }
                break;
            default:
        }
        return examples;
    }

    private static String describe(JsonNode example, Schema schema) {
        if (example.toString().contains(UNKNOWN)) {
            return "values that Docker may add later";
        }
        return schema.kind() == Kind.INTEGER && !example.isNull() ? "a 64-bit integer" : example.toString();
    }

    /**
     * Every field may be absent: older daemons don't know it, newer ones dropped it, Podman never had it.
     */
    @Test
    public void absentFieldsDoNotBreakModels() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (Class<?> type : modelClasses()) {
            List<String> documents = new ArrayList<>();
            documents.add("{}");
            properties(MAPPER.constructType(type)).forEach(property -> documents.add("{\"" + property.getName() + "\":null}"));
            for (String document : documents) {
                Object model;
                try {
                    model = MAPPER.readValue(document, type);
                } catch (IOException | RuntimeException e) {
                    problems.add(name(type) + " cannot be read from " + document);
                    continue;
                }
                callQueries(model, problems);
            }
        }
        for (Object model : innerModels()) {
            callQueries(model, problems);
        }
        Baseline.assertMatches("absent-fields", problems);
    }

    private static void callQueries(Object model, Set<String> problems) {
        for (Method method : model.getClass().getMethods()) {
            if (isQuery(method)) {
                try {
                    Commands.invoke(method, model);
                } catch (NullPointerException e) {
                    problems.add(name(model.getClass()) + "#" + method.getName() + "() fails when fields are absent");
                }
            }
        }
    }

    /**
     * @return empty instances of those models that only exist as a part of another one
     */
    private static List<Object> innerModels() throws Exception {
        List<Object> models = new ArrayList<>();
        for (Class<?> type : apiClasses()) {
            if (isInner(type) && isBean(type.getEnclosingClass())) {
                Constructor<?> constructor = type.getDeclaredConstructor(type.getEnclosingClass());
                constructor.setAccessible(true);
                models.add(constructor.newInstance(newModel(type.getEnclosingClass())));
            }
        }
        return models;
    }

    /**
     * Callbacks run on a background thread, where a NullPointerException hides the error that the daemon reported.
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void absentFieldsDoNotBreakCallbacks() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (Class<?> type : apiClasses()) {
            if (!ResultCallback.class.isAssignableFrom(type) || !isInstantiable(type)) {
                continue;
            }
            Class<?> item = Arrays.stream(type.getMethods())
                .filter(it -> it.getName().equals("onNext") && !it.isBridge() && !it.isSynthetic())
                .map(it -> it.getParameterTypes()[0]).findFirst().orElse(null);
            if (item == null || !DockerObject.class.isAssignableFrom(item) || !isBean(item)) {
                continue;
            }
            for (String document : Arrays.asList("{}", "{\"error\":\"daemon says no\"}")) {
                ResultCallback callback = (ResultCallback) type.getDeclaredConstructor().newInstance();
                try {
                    callback.onNext(MAPPER.readValue(document, item));
                } catch (RuntimeException e) {
                    problems.add(name(type) + "#onNext fails with " + e.getClass().getSimpleName() + " for " + document);
                }
            }
        }
        Baseline.assertMatches("absent-fields-callbacks", problems);
    }

    /**
     * Catches getters that return a different field.
     */
    @Test
    public void gettersReturnTheirOwnField() throws Exception {
        List<Object> models = modelClasses().stream().map(ModelGuardrailTest::newModel).collect(Collectors.toList());
        models.addAll(innerModels());
        Set<String> problems = new TreeSet<>();
        for (Object model : models) {
            Class<?> type = model.getClass();
            List<Field> fields = modelFields(type).stream()
                .filter(field -> !Modifier.isFinal(field.getModifiers())).collect(Collectors.toList());
            // Some models come with values, which must not be mistaken for the one that is set below.
            for (Field field : fields) {
                if (!field.getType().isPrimitive()) {
                    field.setAccessible(true);
                    field.set(model, null);
                }
            }
            for (Field field : fields) {
                Method getter = getter(type, field.getName(), field.getGenericType());
                if (getter == null) {
                    continue;
                }
                field.setAccessible(true);
                Object before = field.get(model);
                for (Object value : Samples.candidates(Samples.resolve(type, field.getGenericType()))) {
                    field.set(model, value);
                    if (!value.equals(Commands.invoke(getter, model))) {
                        problems.add(name(getter.getDeclaringClass()) + "#" + getter.getName() + "() does not return " + field.getName());
                    }
                }
                field.set(model, before);
            }
        }
        Baseline.assertMatches("getters", problems);
    }

    /**
     * Catches setters that store the value in the wrong place or break the call chain.
     */
    @Test
    public void settersStoreTheirOwnField() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (Class<?> type : modelClasses()) {
            JsonNode unchanged = FIELDS.valueToTree(newModel(type));
            Map<JsonNode, String> setterByResult = new HashMap<>();
            for (Method setter : Samples.allSetters(type)) {
                String name = name(type) + "#" + setter.getName();
                String property = setter.getName().replaceFirst("^(with|set)", "");
                Method getter = getter(type, property, setter.getGenericParameterTypes()[0]);
                List<Object> values = Samples.candidates(Samples.resolve(type, setter.getGenericParameterTypes()[0]));
                Set<JsonNode> results = new HashSet<>();
                for (Object value : values) {
                    Object model = newModel(type);
                    if (Commands.invoke(setter, model, value) != model && setter.getReturnType() != void.class) {
                        problems.add(name + " does not return the object itself");
                    }
                    if (getter != null) {
                        Object stored = Commands.invoke(getter, model);
                        boolean encodes = type == SecretSpec.class && setter.getName().equals("withData");
                        Object expected = encodes
                            ? Base64.getEncoder().encodeToString(((String) value).getBytes(StandardCharsets.UTF_8)) : value;
                        if (!Arrays.deepEquals(new Object[] {expected}, new Object[] {stored})) {
                            problems.add(name + " does not change " + getter.getName() + "()");
                        }
                    }
                    JsonNode result = FIELDS.valueToTree(model);
                    results.add(result);
                    String other = result.equals(unchanged) ? null : setterByResult.putIfAbsent(result, property);
                    if (other != null && !other.equals(property)) {
                        problems.add(name + " does the same as the one for " + other);
                    }
                }
                // Not every setter has a getter with the same name and type.
                if (results.equals(Collections.singleton(unchanged))) {
                    problems.add(name + " has no effect");
                } else if (results.size() < values.stream().map(it -> (JsonNode) FIELDS.valueToTree(it)).distinct().count()) {
                    problems.add(name + " does the same for different values");
                }
            }
        }
        Baseline.assertMatches("setters", problems);
    }

    /**
     * Catches readers and writers that contradict each other, or that are missing.
     */
    @Test
    public void modelsSurviveARoundTrip() {
        // MAPPER also keeps what it has read as raw values, which would bring back what the properties have lost.
        ObjectMapper withoutRawValues = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
        Set<String> problems = new TreeSet<>();
        for (Class<?> type : apiClasses()) {
            if (!DockerObject.class.isAssignableFrom(type) && !Serializable.class.isAssignableFrom(type) || type.isInterface()
                || Throwable.class.isAssignableFrom(type) || Modifier.isAbstract(type.getModifiers())) {
                continue;
            }
            List<Object> models = Samples.candidates(type);
            for (int i = 0; i < models.size(); i++) {
                // The last one comes from the constructor with the fewest parameters.
                String name = (i == models.size() - 1 && hasDefaultConstructor(type) ? "empty " : "") + name(type)
                    + (models.get(i) instanceof Enum ? "." + ((Enum<?>) models.get(i)).name() : "");
                try {
                    JsonNode written = MAPPER.readTree(withoutRawValues.writeValueAsString(models.get(i)));
                    Object read = withoutRawValues.readValue(written.toString(), type);
                    if (!written.equals(MAPPER.readTree(withoutRawValues.writeValueAsString(read)))) {
                        problems.add(name + " changes when it is written and read");
                    }
                    findLosses(name + " loses ", FIELDS.valueToTree(models.get(i)), FIELDS.valueToTree(read), problems);
                } catch (IOException | RuntimeException e) {
                    problems.add(name + " cannot be written and read");
                }
            }
        }
        Baseline.assertMatches("round-trip", problems);
    }

    /**
     * Goes down to the single values, so that a known loss does not hide another one next to it.
     */
    private static void findLosses(String path, JsonNode before, JsonNode after, Set<String> problems) {
        if (before.isObject() && before.size() > 0 && after != null && after.isObject()) {
            before.fieldNames().forEachRemaining(field ->
                findLosses(path + (path.endsWith(" ") ? "" : ".") + field, before.get(field), after.get(field), problems));
        } else if (before.isArray() && after != null && after.isArray() && before.size() == after.size()) {
            for (int i = 0; i < before.size(); i++) {
                findLosses(path + "[]", before.get(i), after.get(i), problems);
            }
        } else if (!before.equals(after)) {
            problems.add(path.endsWith(" ") ? path + "its value" : path);
        }
    }

    private static boolean hasDefaultConstructor(Class<?> type) {
        return Arrays.stream(type.getConstructors()).anyMatch(it -> it.getParameterCount() == 0);
    }

    /**
     * Samples are writable, and the Engine API no longer describes what old daemons send here.
     */
    @Test
    public void volumesKnowWhetherTheyAreWritable() throws IOException {
        for (AccessMode mode : AccessMode.values()) {
            String json = "{\"/data\":" + mode.toBoolean() + "}";
            assertEquals(mode, MAPPER.readValue(json, VolumeRW.class).getAccessMode());
            assertEquals(mode, MAPPER.readValue(json, VolumesRW.class).getVolumesRW()[0].getAccessMode());
            assertEquals(json, MAPPER.writeValueAsString(MAPPER.readValue(json, VolumeRW.class)));
            assertEquals(json, MAPPER.writeValueAsString(MAPPER.readValue(json, VolumesRW.class)));
        }
    }

    /**
     * Docker knows short forms for these, on the command line and in its answers.
     */
    @Test
    public void shortFormsAreUnderstood() {
        Set<String> problems = new TreeSet<>();
        for (String options : Arrays.asList("rw", "ro", "rw,Z", "ro,z", "ro,nocopy", "rw,shared", "ro,rslave", "ro,z,nocopy,private")) {
            checkShortForm("/a:/b:" + options, Bind::parse, problems);
        }
        for (String mode : Arrays.asList("rw", "ro")) {
            checkShortForm("container:" + mode, VolumesFrom::parse, problems);
        }
        for (String policy : Arrays.asList("no", "always", "unless-stopped", "on-failure", "on-failure:3")) {
            checkShortForm(policy, RestartPolicy::parse, problems);
        }
        for (String protocol : Arrays.asList("tcp", "udp", "sctp")) {
            checkShortForm("80/" + protocol, ExposedPort::parse, problems);
        }
        for (String binding : Arrays.asList("80", "127.0.0.1", "127.0.0.1:80", "8000-8010", "127.0.0.1:8000-8010")) {
            checkShortForm(binding, Ports.Binding::parse, problems);
        }
        checkShortForm("container:alias", Link::parse, problems);
        if (!Link.parse("/container:/other/alias").toString().equals("container:alias")) {
            problems.add("Link as the daemon returns it");
        }
        Baseline.assertMatches("short-forms", problems);
    }

    private static void checkShortForm(String text, Function<String, ?> parser, Set<String> problems) {
        try {
            String actual = parser.apply(text).toString();
            if (!actual.equals(text)) {
                problems.add(text + " becomes " + actual);
            }
        } catch (RuntimeException e) {
            problems.add(text + " is rejected");
        }
    }

    /**
     * Models are compared and logged by applications.
     */
    @Test
    public void modelsHaveValueSemantics() throws Exception {
        Set<String> problems = new TreeSet<>();
        List<Class<?>> types = modelClasses();
        innerModels().forEach(model -> types.add(model.getClass()));
        for (Class<?> type : types) {
            for (Method method : Arrays.asList(Object.class.getMethod("equals", Object.class),
                Object.class.getMethod("hashCode"), Object.class.getMethod("toString"))) {
                if (type.getMethod(method.getName(), method.getParameterTypes()).getDeclaringClass() == Object.class) {
                    problems.add(name(type) + " does not implement " + method.getName());
                }
            }
        }
        Baseline.assertMatches("value-semantics", problems);
    }

    /**
     * Commands and models end up in log files.
     */
    @Test
    public void toStringDoesNotRevealSecrets() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (Class<?> type : modelClasses()) {
            for (Field field : modelFields(type)) {
                Class<?> owner = field.getDeclaringClass();
                boolean secret = field.getName().matches("(?i).*(password|secret|token).*|auth")
                    || owner == SwarmJoinTokens.class || owner == SecretSpec.class && field.getName().equals("data");
                if (secret && Samples.resolve(type, field.getGenericType()) == String.class) {
                    Object model = newModel(type);
                    field.setAccessible(true);
                    field.set(model, Commands.PASSWORD);
                    if (model.toString().contains(Commands.PASSWORD)) {
                        problems.add(name(type) + "#toString() reveals " + field.getName());
                    }
                }
            }
        }
        for (Commands command : Commands.all()) {
            DockerCmd<?> instance = command.create(new RecordingDockerHttpClient(200, "{}"));
            if (instance.toString().contains(Commands.PASSWORD)) {
                problems.add(command + "#toString() reveals the registry password");
            }
        }
        Baseline.assertMatches("secrets", problems);
    }

    private static Object newModel(Class<?> type) {
        try {
            return MAPPER.readValue("{}", type);
        } catch (IOException e) {
            // Some fields are mandatory.
            return Samples.of(type);
        }
    }

    private static List<Field> modelFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        Set<String> names = new HashSet<>();
        // The most specific declaration wins. DockerObject only stores raw JSON.
        for (Class<?> current = type; current != Object.class && current != DockerObject.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && !field.isSynthetic() && names.add(field.getName())) {
                    fields.add(field);
                }
            }
        }
        return fields;
    }

    private static Method getter(Class<?> type, String property, Type propertyType) {
        TypeToken<?> model = TypeToken.of(type);
        Class<?> returnType = model.resolveType(propertyType).getRawType();
        for (Method method : type.getMethods()) {
            if (method.getParameterCount() == 0 && !method.isBridge()
                && method.getName().matches("(?i)(get|is|has)?" + Pattern.quote(property) + (returnType == Long.class ? "(Long)?" : ""))
                && Primitives.wrap(model.resolveType(method.getGenericReturnType()).getRawType()) == Primitives.wrap(returnType)) {
                return method;
            }
        }
        return null;
    }

    private static boolean isQuery(Method method) {
        return method.getParameterCount() == 0 && !Modifier.isStatic(method.getModifiers()) && !method.isBridge()
            && method.getDeclaringClass() != Object.class && method.getReturnType() != void.class;
    }

    /**
     * @return whether Jackson maps the JSON properties of this class one by one
     */
    private static boolean isBean(Class<?> type) {
        if (!type.getName().startsWith("com.github.dockerjava.api") || !isInstantiable(type)) {
            return false;
        }
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.isAnnotationPresent(JsonValue.class)
                    || method.isAnnotationPresent(JsonCreator.class) && !hasNamedParameters(method)) {
                    return false;
                }
            }
        }
        return !properties(MAPPER.constructType(type)).isEmpty();
    }

    private static boolean isInner(Class<?> type) {
        return type.getName().startsWith("com.github.dockerjava.api") && type.isMemberClass()
            && !Modifier.isStatic(type.getModifiers()) && !type.isInterface() && !type.isEnum();
    }

    private static boolean isInstantiable(Class<?> type) {
        if (type.isEnum() || type.isInterface() || Modifier.isAbstract(type.getModifiers())) {
            return false;
        }
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            if (constructor.getParameterCount() == 0
                || constructor.isAnnotationPresent(JsonCreator.class) && hasNamedParameters(constructor)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return whether a creator gets JSON properties, and not a text or the whole object
     */
    private static boolean hasNamedParameters(Executable creator) {
        return Arrays.stream(creator.getParameters()).allMatch(it -> it.isAnnotationPresent(JsonProperty.class));
    }

    private static List<Class<?>> modelClasses() {
        List<Class<?>> classes = apiClasses().stream()
            .filter(it -> !ResultCallback.class.isAssignableFrom(it) && isBean(it))
            .collect(Collectors.toList());
        if (!classes.contains(InspectContainerResponse.class)) {
            throw new IllegalStateException("Model classes were not found, this test would check nothing");
        }
        return classes;
    }

    private static List<Class<?>> apiClasses() {
        List<Class<?>> classes = new ArrayList<>();
        try {
            for (ClassPath.ClassInfo info : ClassPath.from(DockerObject.class.getClassLoader()).getAllClasses()) {
                if (info.getPackageName().startsWith("com.github.dockerjava.api") && !info.getName().endsWith("Test")) {
                    Class<?> type = info.load();
                    boolean productCode = type.getProtectionDomain().getCodeSource().getLocation()
                        .equals(DockerObject.class.getProtectionDomain().getCodeSource().getLocation());
                    if (productCode && type != DockerObjectAccessor.class) {
                        classes.add(type);
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return classes;
    }

    private static String name(Class<?> type) {
        return type.getName().substring(type.getName().lastIndexOf('.') + 1).replace('$', '.');
    }
}
