package com.github.dockerjava.guardrails;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.dockerjava.api.async.ResultCallbackTemplate;
import com.github.dockerjava.api.command.AsyncDockerCmd;
import com.github.dockerjava.api.command.DockerCmd;
import com.github.dockerjava.api.command.SyncDockerCmd;
import com.github.dockerjava.api.exception.BadRequestException;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotAcceptableException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.exception.UnauthorizedException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.core.ConfigFixture;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.guardrails.RecordingDockerHttpClient.Recorded;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/**
 * Sends every command, once as it is and once for each {@code withX} method, and looks at the request.
 */
public class CommandGuardrailTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Catches options that are ignored, sent under the name of another option, or break the call chain.
     */
    @Test
    public void everyOptionChangesTheRequestInItsOwnWay() {
        Set<String> problems = new TreeSet<>();
        for (Commands command : Commands.all()) {
            Map<String, String> optionByRequest = new HashMap<>();
            for (Method option : Samples.setters(command.type())) {
                String name = command + "#" + describe(option);
                String unchanged = send(command, null).toString();
                boolean effective = false;
                for (Object value : Commands.values(option)) {
                    String request;
                    try {
                        request = send(command, option, new Object[] {value}).toString();
                    } catch (ChainBrokenException e) {
                        problems.add(name + " does not return the command");
                        effective = true;
                        break;
                    } catch (RuntimeException e) {
                        problems.add(name + " fails with " + e.getClass().getSimpleName()
                            + (Samples.hasDuplicates(value) ? " for duplicates" : ""));
                        effective = true;
                        continue;
                    }
                    if (request.equals(unchanged)) {
                        continue;
                    }
                    effective = true;
                    String other = optionByRequest.putIfAbsent(request, option.getName());
                    if (other != null && !other.equals(option.getName())) {
                        problems.add(name + " sends the same as " + other);
                    }
                }
                if (!effective) {
                    problems.add(name + " has no effect on the request");
                }
            }
        }
        Baseline.assertMatches("command-options", problems);
    }

    @Test
    public void everyArgumentOfAnOptionChangesTheRequest() {
        Set<String> problems = new TreeSet<>();
        for (Commands command : Commands.all()) {
            for (Method option : Samples.setters(command.type(), true)) {
                String name = command + "#" + option.getName();
                Type[] types = option.getGenericParameterTypes();
                Object[] arguments = firstValues(option);
                Recorded request = send(command, option, arguments);
                if (types.length == 0 && request.toString().equals(send(command, null).toString())) {
                    problems.add(name + "() has no effect on the request");
                }
                for (int i = 0; i < types.length; i++) {
                    Object[] changed = arguments.clone();
                    changed[i] = types[i] == int.class ? Integer.valueOf((int) arguments[i] + 1)
                        : types[i] == String.class ? arguments[i] + "-changed" : Samples.candidates(types[i]).get(1);
                    if (send(command, option, changed).toString().equals(request.toString())) {
                        problems.add(name + " ignores argument " + (i + 1));
                    }
                }
            }
        }
        Baseline.assertMatches("command-option-arguments", problems);
    }

    /**
     * Catches wrong endpoints, misspelled parameters, JSON of the wrong shape and values that are encoded twice.
     */
    @Test
    public void everyRequestIsPartOfTheEngineApi() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (Commands command : Commands.all()) {
            check(command, send(command, null), problems);
            for (Method option : Samples.setters(command.type())) {
                for (Object value : Commands.values(option)) {
                    Recorded request;
                    try {
                        request = send(command, option, new Object[] {value});
                    } catch (RuntimeException e) {
                        // Reported by everyOptionChangesTheRequestInItsOwnWay.
                        continue;
                    }
                    check(command, request, problems);
                }
            }
            for (Method option : Samples.setters(command.type(), true)) {
                check(command, send(command, option, firstValues(option)), problems);
            }
        }
        Baseline.assertMatches("engine-api-requests", problems);
    }

    /**
     * The version belongs into the path and nowhere else. By default there is none, then the daemon uses its own.
     */
    @Test
    public void requestsWithoutApiVersionAreTheSame() throws Exception {
        for (Commands command : Commands.all()) {
            Commands unversioned = command.withoutApiVersion();
            assertSameWithoutVersion(command.toString(), send(command, null), send(unversioned, null));
            for (Method option : Samples.setters(command.type())) {
                Object value = Commands.values(option).get(0);
                // A stream can only be read once.
                if (!(value instanceof InputStream)) {
                    assertSameWithoutVersion(command + "#" + describe(option),
                        send(command, option, new Object[] {value}), send(unversioned, option, new Object[] {value}));
                }
            }
        }
    }

    private static void assertSameWithoutVersion(String name, Recorded versioned, Recorded unversioned) throws IOException {
        String configs = unversioned.headers.get("X-Registry-Config");
        if (configs != null) {
            // Old daemons want the credentials in "configs", which the others take for a registry without credentials.
            ObjectNode json = (ObjectNode) MAPPER.readTree(Base64.getUrlDecoder().decode(configs));
            json.remove("configs");
            assertEquals(name, MAPPER.readTree(Base64.getUrlDecoder().decode(versioned.headers.get("X-Registry-Config"))), json);
            unversioned.headers.put("X-Registry-Config", versioned.headers.get("X-Registry-Config"));
        }
        assertEquals(name, versioned.toString().replaceFirst("/v" + Commands.API_VERSION + "/", "/"), unversioned.toString());
    }

    /**
     * An option that nobody has set is left to the daemon, and one that was switched off must not turn into its default.
     */
    @Test
    public void defaultsAreLeftToTheDaemon() {
        Set<String> problems = new TreeSet<>();
        for (Commands command : Commands.all()) {
            RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(200, "{}");
            Recorded unchanged;
            try {
                unchanged = Commands.send(command.createIncomplete(httpClient), httpClient);
            } catch (RuntimeException e) {
                // This command has mandatory options.
                continue;
            }
            EngineApi.Operation operation = findOperation(unchanged);
            if (operation == null) {
                continue;
            }
            for (String name : unchanged.query.keySet()) {
                if (operation.queryParameters().contains(name)
                    && !unchanged.query.get(name).toString().contains("initial-value")
                    && !unchanged.query.get(name).toString().equals("[" + operation.defaultValue(name) + "]")) {
                    problems.add(command + " sends " + name + "=" + unchanged.query.get(name).first() + " without being asked to");
                }
            }

            for (Method option : Samples.setters(command.type())) {
                Set<String> effective = new HashSet<>();
                List<Object> values = Commands.values(option);
                for (Object value : values) {
                    RecordingDockerHttpClient optionClient = new RecordingDockerHttpClient(200, "{}");
                    try {
                        DockerCmd<?> instance = command.createIncomplete(optionClient);
                        Commands.invoke(option, instance, value);
                        Recorded request = Commands.send(instance, optionClient);
                        for (String name : operation.queryParameters()) {
                            String byDefault = operation.defaultValue(name);
                            if (byDefault != null) {
                                request.query.putIfAbsent(name, new TreeSet<>(Collections.singletonList(byDefault)));
                            }
                        }
                        effective.add(request.toString());
                    } catch (RuntimeException e) {
                        problems.add(command + "#" + describe(option) + " fails on its own with " + e.getClass().getSimpleName()
                            + (Samples.hasDuplicates(value) ? " for duplicates" : ""));
                    }
                }
                if (values.equals(Arrays.asList(true, false)) && effective.size() == 1) {
                    problems.add(command + "#" + describe(option) + " means the same for true and false");
                }
            }
        }
        Baseline.assertMatches("command-defaults", problems);
    }

    /**
     * Whatever goes wrong in the daemon must end up in an exception that says so.
     */
    @Test
    public void daemonErrorsReachTheCaller() throws Exception {
        Set<String> problems = new TreeSet<>();
        String message = "daemon says no";
        String json = "{\"message\":\"" + message + "\"}";
        String progress = "{\"stream\":\"Successfully built 123\"}\n{\"status\":\"Download complete\"}\n"
            + "{\"error\":\"" + message + "\",\"errorDetail\":{\"message\":\"" + message + "\"}}";
        for (Commands command : Commands.all()) {
            for (int status : new int[] {400, 401, 403, 404, 409, 500, 503}) {
                if (!failsWith(message, command, new RecordingDockerHttpClient(status, json), true)) {
                    problems.add(command + " hides the message of status " + status);
                }
            }
            // These endpoints answer with status 200 before the work starts, errors arrive in the stream.
            if (command.type().getSimpleName().matches("(Build|Load|Pull|Push|Create)Image(Async)?Cmd")
                && !failsWith(message, command, new RecordingDockerHttpClient(200, progress))) {
                problems.add(command + " hides errors that arrive in the progress stream");
            }
        }
        Baseline.assertMatches("daemon-errors", problems);
    }

    @Test
    public void statusCodesHaveTheirOwnExceptions() {
        Map<Integer, Class<?>> exceptions = new TreeMap<>();
        exceptions.put(304, NotModifiedException.class);
        exceptions.put(400, BadRequestException.class);
        exceptions.put(401, UnauthorizedException.class);
        exceptions.put(404, NotFoundException.class);
        exceptions.put(406, NotAcceptableException.class);
        exceptions.put(409, ConflictException.class);
        exceptions.put(500, InternalServerErrorException.class);
        exceptions.put(503, DockerException.class);
        exceptions.forEach((status, type) -> {
            RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(status, "message");
            DockerException exception = assertThrows(DockerException.class, () -> DockerClientImpl
                .getInstance(ConfigFixture.builder(new File("/does/not/exist")).build(), httpClient).infoCmd().exec());
            assertEquals(type, exception.getClass());
            assertEquals(status.intValue(), exception.getHttpStatus());
        });
    }

    /**
     * A client that knows the credentials for a registry uses them, without being told for every command.
     */
    @Test
    public void configuredCredentialsAreUsed() {
        Set<String> problems = new TreeSet<>();
        for (Commands command : Commands.all()) {
            boolean supported = Arrays.stream(command.type().getMethods()).anyMatch(it -> it.getName().matches("with\\w*AuthConfigs?"));
            RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(200, "{}");
            if (supported) {
                Recorded request = Commands.send(command.create(httpClient), httpClient);
                String header = request.headers.getOrDefault("X-Registry-Auth", request.headers.getOrDefault("X-Registry-Config", ""));
                // Only AuthCmd sends them in the body.
                String sent = new String(Base64.getUrlDecoder().decode(header), UTF_8) + new String(request.body, UTF_8);
                if (!sent.contains(Commands.PASSWORD)) {
                    problems.add(command.toString());
                }
            }
        }
        Baseline.assertMatches("credentials", problems);
    }

    /**
     * What we don't understand must not pass for success either.
     */
    @Test
    public void unreadableAnswersReachTheCaller() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (Commands command : Commands.all()) {
            // The others don't look at the answer, or pass it on as it is.
            if (Arrays.<Type>asList(Void.class, InputStream.class, Frame.class).contains(command.responseType())) {
                continue;
            }
            if (!failsWith("", command, new RecordingDockerHttpClient(200, "<html>"))) {
                problems.add(command + " ignores answers that it cannot read");
            }
        }
        Baseline.assertMatches("unreadable-answers", problems);
    }

    /**
     * Only an error in the stream is an error. Docker rewords its progress messages and adds new ones all the time.
     */
    @Test
    public void anyProgressIsAccepted() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (Commands command : Commands.all()) {
            for (String progress : Arrays.asList(
                "{\"status\":\"something new\"}",
                "{\"status\":\"Already exists\"}",
                "{\"status\":\"image: this image was pulled from a legacy registry.\"}",
                "{\"status\":\"Already exists\"}\r\n\r\n{}\r\n{\"status\":\"Download complete\"}\r\n",
                "{\"status\":\"Already exists\"}\r\n{}",
                "{\"status\":\"something new\",\"progressDetail\":{\"current\":5000000000,\"total\":5000000000,\"new\":[]},\"new\":{}}",
                "")) {
                if (command.type().getSimpleName().matches("(Pull|Push)ImageCmd")
                    && failsWith("", command, new RecordingDockerHttpClient(200, progress))) {
                    problems.add(command + " fails for: " + (progress.isEmpty() ? "nothing" : progress.replace("\r\n", " ")));
                }
            }
        }
        Baseline.assertMatches("progress", problems);
    }

    /**
     * Catches responses that are never closed, which keeps their connection busy forever.
     */
    @Test
    public void everyResponseIsClosed() throws Exception {
        // Something that every command takes for a success.
        String answer = "{\"Id\":\"sample-id\",\"status\":\"Download complete\"}";
        Set<String> problems = new TreeSet<>();
        for (Commands command : Commands.all()) {
            for (int status : new int[] {200, 404}) {
                boolean isList = command.responseType().getTypeName().startsWith("java.util.List<");
                RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(status, isList ? "[]" : answer);
                boolean failed = failsWith("", command, httpClient, true);
                assertEquals(command + " with status " + status + " fails", status != 200, failed);
                // The background thread closes the response right after the callback has completed.
                for (int i = 0; i < 6000 && httpClient.openResponses.get() > 0; i++) {
                    Thread.sleep(10);
                }
                if (httpClient.openResponses.get() > 0) {
                    problems.add(command + " with status " + status);
                }
            }
        }
        Baseline.assertMatches("open-responses", problems);
    }

    private static boolean failsWith(String message, Commands command, RecordingDockerHttpClient httpClient) throws Exception {
        return failsWith(message, command, httpClient, false);
    }

    private static boolean failsWith(
        String message, Commands command, RecordingDockerHttpClient httpClient, boolean atOnce
    ) throws Exception {
        DockerCmd<?> instance = command.create(httpClient);
        try {
            if (instance instanceof AsyncDockerCmd) {
                ResultCallbackTemplate<?, ?> callback = ((AsyncDockerCmd<?, ?>) instance).start();
                if (!callback.awaitCompletion(1, TimeUnit.MINUTES)) {
                    throw new AssertionError(command + " never completes");
                }
                if (atOnce) {
                    return false;
                }
                // Such as awaitImageId and awaitStatusCode.
                for (Method method : callback.getClass().getMethods()) {
                    if (method.getName().startsWith("await") && method.getParameterCount() == 0
                        && !method.getName().equals("awaitStarted")) {
                        Commands.invoke(method, callback);
                    }
                }
            } else {
                Object result = ((SyncDockerCmd<?>) instance).exec();
                if (result instanceof InputStream) {
                    ((InputStream) result).close();
                }
            }
            return false;
        } catch (RuntimeException e) {
            return String.valueOf(e.getMessage()).contains(message);
        }
    }

    private static void check(Commands command, Recorded request, Set<String> problems) throws IOException {
        if (!request.path.startsWith("/v" + Commands.API_VERSION + "/")) {
            problems.add(command + " ignores the configured API version");
            return;
        }
        EngineApi.Operation operation = findOperation(request);
        if (operation == null) {
            problems.add(command + ": there is no " + request.method + " " + request.path);
            return;
        }
        Set<String> unknown = new TreeSet<>(request.query.keySet());
        unknown.removeAll(operation.queryParameters());
        unknown.forEach(name -> problems.add(command + ": " + operation + " has no query parameter " + name));
        Set<String> missing = operation.requiredQueryParameters();
        missing.removeAll(request.query.keySet());
        missing.forEach(name -> problems.add(command + ": " + operation + " needs the query parameter " + name));

        for (String name : request.query.keySet()) {
            if (request.query.get(name).size() > 1 && !unknown.contains(name) && !operation.isRepeatable(name)) {
                problems.add(command + ": " + operation + " wants a single value for " + name);
            }
        }
        request.query.forEach((name, values) -> values.forEach(value -> {
            // The latter is a JSON text that contains JSON.
            if (value.matches("(?s).*%[0-9A-Fa-f]{2}.*") || value.startsWith("\"")) {
                problems.add(command + ": query parameter " + name + " is encoded twice");
            }
            if (!unknown.contains(name)) {
                JsonConformance.checkText(command + " query parameter " + name, value, operation.queryParameterSchema(name), problems);
            }
        }));
        if (request.query.containsKey("filters") && !MAPPER.readTree(request.query.get("filters").first()).isObject()) {
            problems.add(command + ": filters are not a JSON object");
        }

        checkCredentials(request, problems);

        EngineApi.Schema schema = operation.requestBody();
        if (request.hasBody && (request.jsonBody == null ? !operation.hasRequestBody() : schema == null)) {
            problems.add(command + ": " + operation + " has no request body");
        } else if (!request.hasBody && operation.needsRequestBody()) {
            problems.add(command + ": " + operation + " needs a request body");
        } else if (request.jsonBody != null) {
            JsonConformance.check(command + " body", MAPPER.readTree(request.jsonBody), schema, problems);
        }
    }

    private static void checkCredentials(Recorded request, Set<String> problems) throws IOException {
        EngineApi.Schema authConfig = EngineApi.get().schema("AuthConfig");
        if (request.headers.containsKey("X-Registry-Auth")) {
            JsonNode json = MAPPER.readTree(Base64.getUrlDecoder().decode(request.headers.get("X-Registry-Auth")));
            JsonConformance.check("X-Registry-Auth", json, authConfig, problems);
        }
        if (request.headers.containsKey("X-Registry-Config")) {
            JsonNode json = MAPPER.readTree(Base64.getUrlDecoder().decode(request.headers.get("X-Registry-Config")));
            json.elements().forEachRemaining(it -> JsonConformance.check("X-Registry-Config", it, authConfig, problems));
        }
    }

    private static EngineApi.Operation findOperation(Recorded request) {
        return EngineApi.get().findOperation(request.method, request.path.replaceFirst("^/v[0-9.]+", ""));
    }

    private static Recorded send(Commands command, Method option, Object... arguments) {
        RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(200, "{}");
        DockerCmd<?> instance = command.create(httpClient, option);
        if (option != null && Commands.invoke(option, instance, arguments) != instance) {
            throw new ChainBrokenException(command + "#" + option.getName() + " does not return the command");
        }
        return Commands.send(instance, httpClient);
    }

    private static Object[] firstValues(Method option) {
        return Arrays.stream(option.getGenericParameterTypes()).map(type -> Samples.candidates(type).get(0)).toArray();
    }

    private static String describe(Method option) {
        return option.getName() + "(" + option.getParameterTypes()[0].getSimpleName() + ")";
    }

    private static final class ChainBrokenException extends RuntimeException {
        ChainBrokenException(String message) {
            super(message);
        }
    }
}
