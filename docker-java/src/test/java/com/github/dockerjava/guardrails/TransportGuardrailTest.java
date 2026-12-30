package com.github.dockerjava.guardrails;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.guardrails.FakeDaemon.Endpoint;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import com.github.dockerjava.jaxrs.JerseyDockerHttpClient;
import com.github.dockerjava.netty.NettyDockerCmdExecFactory;
import com.github.dockerjava.okhttp.OkDockerHttpClient;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.kqueue.KQueue;
import io.netty.util.internal.PlatformDependent;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.SystemUtils;
import org.junit.Assume;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Every transport has to behave the same, over TCP, TLS and Unix sockets.
 */
public class TransportGuardrailTest {

    private static final String API_VERSION = "1.44";

    private static final Logger LOGGER = LoggerFactory.getLogger(TransportGuardrailTest.class);

    private static final Map<String, Function<DockerClientConfig, DockerClient>> TRANSPORTS = new LinkedHashMap<>();

    static {
        TRANSPORTS.put("httpclient5", config -> DockerClientImpl.getInstance(config,
            new ApacheDockerHttpClient.Builder().dockerHost(config.getDockerHost()).sslConfig(config.getSSLConfig()).build()));
        TRANSPORTS.put("okhttp", config -> DockerClientImpl.getInstance(config,
            new OkDockerHttpClient.Builder().dockerHost(config.getDockerHost()).sslConfig(config.getSSLConfig()).build()));
        TRANSPORTS.put("jersey", config -> DockerClientImpl.getInstance(config,
            new JerseyDockerHttpClient.Builder().dockerHost(config.getDockerHost()).sslConfig(config.getSSLConfig()).build()));
        TRANSPORTS.put("netty", config -> DockerClientImpl.getInstance(config)
            .withDockerCmdExecFactory(new NettyDockerCmdExecFactory()));
    }

    @Test
    public void everyTransportIsChecked() {
        Set<String> transports = new TreeSet<>();
        for (File module : new File("..").listFiles(it -> it.getName().startsWith("docker-java-transport-") && new File(it, "pom.xml").exists())) {
            transports.add(module.getName().substring("docker-java-transport-".length()));
        }
        // No transport of its own, and checked by ZerodepGuardrailIT because it only exists as a JAR.
        transports.removeAll(Arrays.asList("tck", "zerodep"));
        assertEquals("Add new transports to this test", transports, new TreeSet<>(TRANSPORTS.keySet()));
    }

    private interface Scenario {
        void run(DockerClient client, FakeDaemon daemon) throws Exception;
    }

    private static boolean nettyUnixAvailable() {
        // Match the native event loop selected by NettyDockerCmdExecFactory.
        return (SystemUtils.IS_OS_LINUX && Epoll.isAvailable()) || (SystemUtils.IS_OS_MAC_OSX && KQueue.isAvailable());
    }

    private static void onEveryTransport(String name, FakeDaemon.Handler handler, Scenario scenario) throws Exception {
        Map<String, Future<?>> results = new LinkedHashMap<>();
        Queue<Closeable> resources = new ConcurrentLinkedQueue<>();
        ExecutorService executor = Executors.newCachedThreadPool(TransportGuardrailTest::daemonThread);
        try {
            Set<String> problems = new TreeSet<>();
            Set<Endpoint> available = Endpoint.available();
            for (Endpoint endpoint : Endpoint.values()) {
                TRANSPORTS.forEach((transport, factory) -> {
                    String description = transport + " over " + endpoint.name().toLowerCase(Locale.ROOT);
                    if (!available.contains(endpoint) || (endpoint == Endpoint.UNIX && transport.equals("netty") && !nettyUnixAvailable())) {
                        LOGGER.info("Skipping {} for {}", description, name);
                        // Only this combination cannot tell us whether its known problems have gone away.
                        Baseline.known("transport-" + name).stream()
                            .filter(line -> line.startsWith(description + ": ")).forEach(problems::add);
                        return;
                    }
                    results.put(description, executor.submit(() -> {
                        run(factory, endpoint, handler, scenario, resources, patience("transport-" + name, description));
                        return null;
                    }));
                });
            }
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
            results.forEach((transport, result) -> {
                try {
                    result.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (Exception e) {
                    LOGGER.info("{}: {}", transport, name, e);
                    problems.add(transport + ": " + reason(e));
                }
            });
            Baseline.assertMatches("transport-" + name, problems);
        } finally {
            // Ends those that hang.
            executor.shutdownNow();
            closeAll(resources);
        }
    }

    /**
     * @return a thread that does not keep the build alive when it hangs
     */
    private static Thread daemonThread(Runnable task) {
        Thread thread = new Thread(task, "transport-guardrail");
        thread.setDaemon(true);
        return thread;
    }

    /**
     * Whoever hangs here was already closed, and reported, by the test.
     */
    private static void closeAll(Collection<Closeable> resources) throws InterruptedException {
        List<Callable<Void>> tasks = new ArrayList<>();
        for (Closeable resource : resources) {
            tasks.add(() -> {
                resource.close();
                return null;
            });
        }
        ExecutorService executor = Executors.newCachedThreadPool(TransportGuardrailTest::daemonThread);
        executor.invokeAll(tasks, 1, TimeUnit.MINUTES);
        executor.shutdownNow();
    }

    /**
     * Nothing that works takes this long, not even on a busy machine. Only waiting for a known problem uses up all of it.
     *
     * @return how many seconds to wait for something that should happen
     */
    private static int patience(String name, String transport) {
        return Baseline.known(name).stream().anyMatch(it -> it.startsWith(transport)) ? 5 : 60;
    }

    /**
     * @return what went wrong, without the details that differ between runs
     */
    private static String reason(Exception e) {
        Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
        if (!(cause instanceof AssertionError)) {
            return cause instanceof TimeoutException ? "hangs" : "fails";
        }
        Matcher words = Pattern.compile("[A-Za-z ]+").matcher(String.valueOf(cause.getMessage()));
        return words.lookingAt() ? words.group().trim() : "wrong result";
    }

    private static void run(
        Function<DockerClientConfig, DockerClient> factory, Endpoint endpoint, FakeDaemon.Handler handler, Scenario scenario,
        Collection<Closeable> resources, int patience
    ) throws Exception {
        try (FakeDaemon daemon = new FakeDaemon(endpoint, handler)) {
            daemon.patience = patience;
            resources.add(daemon);
            DockerClient client = factory.apply(DefaultDockerClientConfig.createDefaultConfigBuilder()
                .withDockerHost(daemon.uri().toString())
                .withDockerTlsVerify(endpoint == Endpoint.TLS)
                .withDockerCertPath(Certificates.DIRECTORY.getPath())
                .withApiVersion(API_VERSION)
                .build());
            resources.add(client);
            try {
                scenario.run(client, daemon);
            } finally {
                client.close();
            }
        }
    }

    private static final FakeDaemon.Handler EMPTY_JSON = (request, in, out) -> {
        FakeDaemon.respond(out, 200, "application/json", "{}".getBytes(UTF_8));
        return true;
    };

    @Test
    public void requestsArriveAsIntended() throws Exception {
        String label = "a b=c&d+e%20/\u00fc\"";
        onEveryTransport("requests", (request, in, out) -> {
            FakeDaemon.respond(out, 200, "application/json", "[]".getBytes(UTF_8));
            return true;
        }, (client, daemon) -> {
            ListContainersCmd cmd = client.listContainersCmd().withLabelFilter(Collections.singletonList(label));
            cmd.exec();
            // Nothing of the first request may be left in the second one.
            cmd.exec();

            assertEquals(2, daemon.requests.size());
            for (FakeDaemon.Request request : daemon.requests) {
                assertEquals("one Host header", 1, request.headers.get("Host").size());
                String[] target = request.target.split("\\?");
                assertEquals("/v" + API_VERSION + "/containers/json", target[0]);
                String filters = Arrays.stream(target[1].split("&")).filter(it -> it.startsWith("filters=")).findFirst().get();
                JsonNode json = new ObjectMapper().readTree(URLDecoder.decode(filters.substring("filters=".length()), "UTF-8"));
                assertEquals(label, json.path("label").path(0).asText());
            }
        });
    }

    /**
     * The proxy settings of the JVM are for the network, and a Unix socket is not part of it.
     */
    @Test
    public void proxySettingsAreFollowed() throws Exception {
        Properties before = (Properties) System.getProperties().clone();
        // It gets requests for the daemon, and it refuses to open tunnels for TLS.
        try (FakeDaemon proxy = new FakeDaemon(Endpoint.TCP, (request, in, out) -> {
            FakeDaemon.respond(out, 403, "application/json", "{}".getBytes(UTF_8));
            return false;
        })) {
            for (String protocol : Arrays.asList("http", "https")) {
                System.setProperty(protocol + ".proxyHost", proxy.uri().getHost());
                System.setProperty(protocol + ".proxyPort", String.valueOf(proxy.uri().getPort()));
            }
            // By default, there is no proxy for the local host.
            System.setProperty("http.nonProxyHosts", "");
            onEveryTransport("proxy", EMPTY_JSON, (client, daemon) -> {
                if (daemon.uri().getScheme().equals("unix")) {
                    client.infoCmd().exec();
                    return;
                }
                assertThrows("ignores the proxy", RuntimeException.class, () -> client.infoCmd().exec());
                String address = daemon.uri().getAuthority();
                assertTrue("fails before it reaches the proxy", proxy.requests.stream().anyMatch(it -> it.target.contains(address)));
            });
        } finally {
            System.setProperties(before);
        }
    }

    @Test
    public void compressedResponsesAreUnpacked() throws Exception {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write("{\"ID\":\"42\"}".getBytes(UTF_8));
        }
        onEveryTransport("compression", (request, in, out) -> {
            // Like Docker, which only compresses for clients that ask for it.
            if (String.valueOf(request.header("Accept-Encoding")).contains("gzip")) {
                FakeDaemon.respond(out, 200, "application/json", compressed.toByteArray(), "Content-Encoding: gzip");
            } else {
                FakeDaemon.respond(out, 200, "application/json", "{\"ID\":\"42\"}".getBytes(UTF_8));
            }
            return true;
        }, (client, daemon) -> assertEquals("42", client.infoCmd().exec().getId()));
    }

    @Test
    public void downloadsAreComplete() throws Exception {
        byte[] large = binaryData(3 * 1024 * 1024 + 7);
        downloadIsComplete("large-downloads", large, archive -> assertArrayEquals("different content", large, IOUtils.toByteArray(archive)));
        byte[] small = binaryData(1000);
        downloadIsComplete("small-downloads", small, archive -> assertArrayEquals("different content", small, IOUtils.toByteArray(archive)));
        downloadIsComplete("single-bytes", small, archive -> {
            for (byte expected : small) {
                assertEquals("different content", expected & 0xff, archive.read());
            }
            assertEquals("no end", -1, archive.read());
        });
    }

    private interface Download {
        void check(InputStream archive) throws IOException;
    }

    private static void downloadIsComplete(String name, byte[] data, Download download) throws Exception {
        onEveryTransport(name, (request, in, out) -> {
            FakeDaemon.respond(out, 200, "application/x-tar", data);
            return true;
        }, (client, daemon) -> {
            try (InputStream archive = client.copyArchiveFromContainerCmd("container", "/").exec()) {
                download.check(archive);
            }
        });
    }

    /**
     * Files can be larger than the memory.
     */
    @Test
    public void downloadsStartBeforeTheFileIsComplete() throws Exception {
        byte[] data = binaryData(1024 * 1024);
        Map<String, CountDownLatch> started = new ConcurrentHashMap<>();
        onEveryTransport("download-start", (request, in, out) -> {
            CountDownLatch latch = started.get(request.target.split("/")[3]);
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/x-tar\r\nContent-Length: " + data.length + "\r\n\r\n").getBytes(UTF_8));
            out.write(data, 0, 1000);
            out.flush();
            try {
                if (!latch.await(1, TimeUnit.MINUTES)) {
                    return false;
                }
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            out.write(data, 1000, data.length - 1000);
            out.flush();
            return true;
        }, (client, daemon) -> {
            String container = UUID.randomUUID().toString();
            started.put(container, new CountDownLatch(1));
            try (InputStream archive = client.copyArchiveFromContainerCmd(container, "/").exec()) {
                assertEquals("different content", data[0] & 0xff, archive.read());
                started.get(container).countDown();
                assertArrayEquals("different content", Arrays.copyOfRange(data, 1, data.length), IOUtils.toByteArray(archive));
            }
        });
    }

    private static byte[] binaryData(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i ^ i >>> 8);
        }
        return data;
    }

    @Test
    public void uploadsAreComplete() throws Exception {
        byte[] data = binaryData(3 * 1024 * 1024 + 7);
        onEveryTransport("uploads", (request, in, out) -> {
            FakeDaemon.respond(out, 200, "application/json", "{}".getBytes(UTF_8));
            return true;
        }, (client, daemon) -> {
            client.loadImageCmd(new ByteArrayInputStream(data)).exec();
            assertArrayEquals(data, daemon.requests.get(0).body);
        });
    }

    @Test
    public void largeJsonIsRead() throws Exception {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < 50_000; i++) {
            json.append(i == 0 ? "" : ",").append("{\"Id\":\"container-").append(i).append("\",\"Image\":\"some-image\"}");
        }
        byte[] body = json.append("]").toString().getBytes(UTF_8);
        onEveryTransport("large-json", (request, in, out) -> {
            FakeDaemon.respond(out, 200, "application/json", body);
            return true;
        }, (client, daemon) -> assertEquals(50_000, client.listContainersCmd().exec().size()));
    }

    @Test
    public void errorsAreReported() throws Exception {
        onEveryTransport("errors", (request, in, out) -> {
            FakeDaemon.respond(out, 404, "application/json", "{\"message\":\"daemon says no\"}".getBytes(UTF_8));
            return true;
        }, (client, daemon) -> {
            try {
                client.inspectContainerCmd("container").exec();
                fail("expected an exception");
            } catch (NotFoundException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("daemon says no"));
            }
        });
    }

    /**
     * The daemon drops idle connections, without announcing it.
     */
    @Test
    public void droppedConnectionsAreReplaced() throws Exception {
        onEveryTransport("dropped-connections", (request, in, out) -> {
            FakeDaemon.respond(out, 200, "application/json", "{}".getBytes(UTF_8));
            return false;
        }, (client, daemon) -> {
            for (int i = 0; i < 5; i++) {
                client.infoCmd().exec();
                waitUntil(daemon, "connection dropped", () -> daemon.openConnections() == 0);
                client.pauseContainerCmd("container").exec();
                waitUntil(daemon, "connection dropped", () -> daemon.openConnections() == 0);
            }
        });
    }

    /**
     * New connections are slow, above all with TLS.
     */
    @Test
    public void connectionsAreReused() throws Exception {
        onEveryTransport("connection-reuse", EMPTY_JSON, (client, daemon) -> {
            for (int i = 0; i < 20; i++) {
                client.infoCmd().exec();
            }
            int connections = daemon.acceptedConnections();
            assertTrue(connections + " connections for 20 requests", connections <= 5);
        });
    }

    @Test
    public void connectionsDoNotPileUp() throws Exception {
        onEveryTransport("leaks", (request, in, out) -> {
            if (request.target.contains("missing")) {
                FakeDaemon.respond(out, 404, "application/json", "{\"message\":\"missing\"}".getBytes(UTF_8));
            } else if (request.method.equals("GET")) {
                return EMPTY_JSON.handle(request, in, out);
            } else {
                out.write("HTTP/1.1 204 No Content\r\n\r\n".getBytes(UTF_8));
            }
            return true;
        }, (client, daemon) -> {
            for (int i = 0; i < 20; i++) {
                client.infoCmd().exec();
                client.pauseContainerCmd("container").exec();
                client.removeContainerCmd("container").exec();
                try {
                    client.inspectContainerCmd("missing").exec();
                } catch (NotFoundException e) {
                    // As intended.
                }
            }
            waitUntil(daemon, "at most a few pooled connections", () -> daemon.openConnections() <= 5);
            client.close();
            waitUntil(daemon, "all connections closed", () -> daemon.openConnections() == 0);
        });
    }

    /**
     * Callers may lose interest in a file before they have read all of it.
     */
    @Test
    public void downloadsCanBeAbandoned() throws Exception {
        onEveryTransport("abandoned-downloads", (request, in, out) -> {
            if (request.target.contains("/archive")) {
                FakeDaemon.respond(out, 200, "application/x-tar", new byte[100_000]);
                return true;
            }
            return EMPTY_JSON.handle(request, in, out);
        }, (client, daemon) -> {
            for (int i = 0; i < 20; i++) {
                client.copyArchiveFromContainerCmd("container", "/").exec().close();
                client.pauseContainerCmd("container").exec();
            }
            waitUntil(daemon, "at most a few pooled connections", () -> daemon.openConnections() <= 5);
        });
    }

    /**
     * Data has to flow through, large files and chatty containers must not fill the memory.
     */
    @Test
    public void memoryIsReleased() throws Exception {
        Assume.assumeTrue("GC timing varies. Run this diagnostic with -Ddockerjava.transport.memory=true",
            Boolean.getBoolean("dockerjava.transport.memory"));
        ExecutorService executor = Executors.newSingleThreadExecutor(TransportGuardrailTest::daemonThread);
        Queue<Closeable> resources = new ConcurrentLinkedQueue<>();
        try {
            Set<String> problems = executor.submit(() -> findUnreleasedMemory(resources)).get(10, TimeUnit.MINUTES);
            Baseline.assertMatches("transport-memory", problems);
        } finally {
            executor.shutdownNow();
            closeAll(resources);
        }
    }

    private static Set<String> findUnreleasedMemory(Queue<Closeable> resources) throws Exception {
        int megabytes = 64;
        byte[] frame = FakeDaemon.frame(1, new byte[64 * 1024]);
        byte[] archive = new byte[1024 * 1024];
        FakeDaemon.Handler handler = (request, in, out) -> {
            if (request.target.contains("/archive")) {
                FakeDaemon.respond(out, 200, "application/x-tar", archive);
                return true;
            }
            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.docker.raw-stream\r\n\r\n".getBytes(UTF_8));
            for (int i = 0; i < megabytes * 16; i++) {
                out.write(frame);
            }
            out.flush();
            while (in.read() >= 0) {
                continue;
            }
            return false;
        };
        Set<String> problems = new TreeSet<>();
        for (Map.Entry<String, Function<DockerClientConfig, DockerClient>> transport : TRANSPORTS.entrySet()) {
            run(transport.getValue(), Endpoint.TCP, handler, (client, daemon) -> {
                client.copyArchiveFromContainerCmd("container", "/").exec().close();
                for (boolean complete : new boolean[] {true, false}) {
                    long before = usedMemory();
                    for (int i = 0; i < megabytes; i++) {
                        try (InputStream in = client.copyArchiveFromContainerCmd("container", "/").exec()) {
                            in.read();
                            if (complete) {
                                IOUtils.skipFully(in, archive.length - 1);
                            }
                        }
                    }
                    if (!isReleased(before, megabytes * 1024 * 1024 / 2, daemon.patience)) {
                        problems.add(transport.getKey() + " keeps " + (complete ? "" : "partially ") + "read files in memory");
                    }
                }

                long before = usedMemory();
                CountDownLatch received = new CountDownLatch(1);
                AtomicLong size = new AtomicLong();
                try (ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame object) {
                        if (size.addAndGet(object.getPayload().length) >= megabytes * 1024 * 1024L) {
                            received.countDown();
                        }
                    }
                }) {
                    client.logContainerCmd("container").withFollowStream(true).withStdOut(true).exec(callback);
                    assertTrue(transport.getKey(), received.await(1, TimeUnit.MINUTES));
                    if (!isReleased(before, megabytes * 1024 * 1024 / 2, daemon.patience)) {
                        problems.add(transport.getKey() + " keeps container output in memory");
                    }
                }
            }, resources, patience("transport-memory", transport.getKey()));
        }
        return problems;
    }

    /**
     * Threads in the background may need a moment to let go of what they have worked on.
     */
    private static boolean isReleased(long before, long tolerance, int patience) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(patience);
        while (usedMemory() - before > tolerance) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(100);
        }
        return true;
    }

    private static long usedMemory() {
        System.gc();
        System.gc();
        long nettyMemory = Math.max(0, PlatformDependent.usedDirectMemory());
        return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory() + nettyMemory;
    }

    @Test
    public void followedStreamsDeliverAtOnceAndCanBeClosed() throws Exception {
        onEveryTransport("streams", (request, in, out) -> {
            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.docker.raw-stream\r\n\r\n".getBytes(UTF_8));
            out.write(FakeDaemon.frame(1, "first".getBytes(UTF_8)));
            out.flush();
            // Nothing else happens in this container, and the daemon only notices that the client has left.
            while (in.read() >= 0) {
                continue;
            }
            return false;
        }, (client, daemon) -> {
            Output output = new Output("first".length());
            client.logContainerCmd("container").withFollowStream(true).withStdOut(true).exec(output);
            assertTrue("no output", output.received.await(daemon.patience, TimeUnit.SECONDS));
            assertEquals("first", output.toString());
            output.close();
            waitUntil(daemon, "connection closed", () -> daemon.openConnections() == 0);
            assertTrue("transport does not finish", output.ended.await(daemon.patience, TimeUnit.SECONDS));
        });
    }

    /**
     * What a container prints first gets lost, unless the daemon hears about the attach before the start.
     */
    @Test
    public void commandsCanRelyOnAStartedStream() throws Exception {
        Map<String, CountDownLatch> started = new ConcurrentHashMap<>();
        onEveryTransport("attach", (request, in, out) -> {
            CountDownLatch latch = started.get(request.target.split("/")[3]);
            if (request.target.contains("/start")) {
                latch.countDown();
                out.write("HTTP/1.1 204 No Content\r\n\r\n".getBytes(UTF_8));
                return true;
            }
            // Starting a request takes a moment.
            sleep(200);
            assertEquals("not started yet", 1, latch.getCount());
            startSession(request, out);
            try {
                latch.await();
            } catch (InterruptedException e) {
                return false;
            }
            out.write(FakeDaemon.frame(1, "first".getBytes(UTF_8)));
            return false;
        }, (client, daemon) -> {
            String container = UUID.randomUUID().toString();
            started.put(container, new CountDownLatch(1));
            Output output = new Output("first".length());
            client.attachContainerCmd(container).withFollowStream(true).withStdOut(true).exec(output);
            assertTrue("not attached", output.awaitStarted(daemon.patience, TimeUnit.SECONDS));
            client.startContainerCmd(container).exec();
            assertTrue("no output", output.received.await(daemon.patience, TimeUnit.SECONDS));
            assertEquals("first", output.toString());
        });
    }

    @Test
    public void stdinIsForwardedWhileItIsOpen() throws Exception {
        onEveryTransport("stdin", (request, in, out) -> {
            startSession(request, out);
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int next;
            do {
                next = in.read();
                if (next < 0) {
                    return false;
                }
                line.write(next);
            } while (next != '\n');
            out.write(FakeDaemon.frame(1, line.toByteArray()));
            return false;
        }, (client, daemon) -> {
            try (PipedOutputStream input = new PipedOutputStream(); PipedInputStream stdin = new PipedInputStream(input)) {
                byte[] text = {'h', 'i', (byte) 0xff, 0, '\n'};
                Output output = new Output(text.length);
                client.execStartCmd("exec").withDetach(false).withTty(false).withStdIn(stdin).exec(output);
                input.write(text);
                input.flush();
                assertTrue("no output", output.received.await(daemon.patience, TimeUnit.SECONDS));
                assertArrayEquals(text, output.bytes());
                assertTrue("callback not completed", output.awaitCompletion(daemon.patience, TimeUnit.SECONDS));
            }
        });
    }

    /**
     * Commands such as "cat" and "tar" only finish when they see the end of their input.
     */
    @Test
    public void endOfStdinReachesTheContainer() throws Exception {
        onEveryTransport("stdin-end", (request, in, out) -> {
            startSession(request, out);
            byte[] input = IOUtils.toByteArray(in);
            sleep(200);
            out.write(FakeDaemon.frame(1, input));
            return false;
        }, (client, daemon) -> {
            Output output = new Output("text".length());
            client.execStartCmd("exec").withDetach(false).withTty(false)
                .withStdIn(new ByteArrayInputStream("text".getBytes(UTF_8))).exec(output);
            assertTrue("no output", output.received.await(daemon.patience, TimeUnit.SECONDS));
            assertEquals("text", output.toString());
        });
    }

    private static void startSession(FakeDaemon.Request request, OutputStream out) throws IOException {
        boolean upgrade = request.header("Upgrade") != null;
        out.write(((upgrade ? "HTTP/1.1 101 UPGRADED\r\nConnection: Upgrade\r\nUpgrade: tcp\r\n" : "HTTP/1.1 200 OK\r\n")
            + "Content-Type: application/vnd.docker.raw-stream\r\n\r\n").getBytes(UTF_8));
        out.flush();
    }

    private static void sleep(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void waitUntil(FakeDaemon daemon, String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(daemon.patience);
        while (!condition.getAsBoolean()) {
            assertFalse("still waiting for " + what, System.nanoTime() > deadline);
            Thread.sleep(10);
        }
    }

    private static final class Output extends ResultCallback.Adapter<Frame> {
        private final ByteArrayOutputStream content = new ByteArrayOutputStream();
        private final CountDownLatch received;

        /** The transport is done with the request. {@link #awaitCompletion()} also ends when a test closes the callback. */
        private final CountDownLatch ended = new CountDownLatch(1);

        /**
         * @param size after how many bytes the output is complete, it may arrive in pieces
         */
        Output(int size) {
            received = new CountDownLatch(size);
        }

        @Override
        public synchronized void onNext(Frame frame) {
            content.write(frame.getPayload(), 0, frame.getPayload().length);
            for (int i = 0; i < frame.getPayload().length; i++) {
                received.countDown();
            }
        }

        @Override
        public void onComplete() {
            super.onComplete();
            ended.countDown();
        }

        @Override
        public void onError(Throwable throwable) {
            super.onError(throwable);
            ended.countDown();
        }

        synchronized byte[] bytes() {
            return content.toByteArray();
        }

        @Override
        public String toString() {
            return new String(bytes(), StandardCharsets.UTF_8);
        }
    }
}
