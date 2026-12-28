package com.github.dockerjava.guardrails;

import com.github.dockerjava.transport.DockerHttpClient;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.io.IOUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

/**
 * A daemon that gives the same answer to everything and remembers what it was asked.
 */
class RecordingDockerHttpClient implements DockerHttpClient {

    static final class Recorded {
        final String method;
        final String path;
        final Map<String, TreeSet<String>> query = new TreeMap<>();
        final Map<String, String> headers;
        final boolean hasBody;
        final byte[] body;
        final byte[] jsonBody;
        final byte[] hijackedInput;

        private Recorded(Request request) throws IOException {
            method = request.method();
            String[] pathAndQuery = request.path().split("\\?", 2);
            path = pathAndQuery[0];
            if (pathAndQuery.length == 2) {
                for (String parameter : pathAndQuery[1].split("&")) {
                    String[] keyAndValue = parameter.split("=", 2);
                    query.computeIfAbsent(keyAndValue[0], it -> new TreeSet<>())
                        .add(URLDecoder.decode(keyAndValue[1], "UTF-8"));
                }
            }
            headers = new TreeMap<>(request.headers());
            jsonBody = request.bodyBytes();
            InputStream input = request.body();
            hasBody = input != null;
            body = read(input);
            hijackedInput = read(request.hijackedInput());
        }

        private static byte[] read(InputStream input) throws IOException {
            return input == null ? new byte[0] : IOUtils.toByteArray(input);
        }

        @Override
        public String toString() {
            return method + " " + path + " " + query + " " + headers + " " + describe(body) + " " + describe(hijackedInput);
        }

        /**
         * Archives contain the current time, which would make every request look different.
         */
        private static String describe(byte[] body) {
            boolean compressed = body.length > 2 && body[0] == (byte) 0x1f && body[1] == (byte) 0x8b;
            StringBuilder description = new StringBuilder(compressed ? "compressed " : "");
            try (InputStream content = compressed ? new GZIPInputStream(new ByteArrayInputStream(body)) : new ByteArrayInputStream(body)) {
                byte[] bytes = IOUtils.toByteArray(content);
                if (bytes.length < 512 || !new String(bytes, 257, 5, StandardCharsets.ISO_8859_1).equals("ustar")) {
                    return description.append(new String(bytes, StandardCharsets.ISO_8859_1)).toString();
                }
                TarArchiveInputStream archive = new TarArchiveInputStream(new ByteArrayInputStream(bytes));
                for (TarArchiveEntry entry = archive.getNextTarEntry(); entry != null; entry = archive.getNextTarEntry()) {
                    description.append(Arrays.asList(entry.getName(), entry.getLinkName(), entry.getMode(),
                        new String(IOUtils.toByteArray(archive), StandardCharsets.ISO_8859_1)));
                }
                return description.toString();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    final AtomicInteger openResponses = new AtomicInteger();

    final BlockingQueue<Recorded> requests = new LinkedBlockingQueue<>();

    private final int status;
    private final byte[] response;

    RecordingDockerHttpClient(int status, String response) {
        this.status = status;
        this.response = response.getBytes(StandardCharsets.UTF_8);
    }

    Recorded take() throws InterruptedException {
        Recorded recorded = requests.poll(1, TimeUnit.MINUTES);
        if (recorded == null) {
            throw new AssertionError("The command did not send a request");
        }
        return recorded;
    }

    InputStream body() {
        return new ByteArrayInputStream(response);
    }

    @Override
    public Response execute(Request request) {
        try {
            requests.add(new Recorded(request));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        openResponses.incrementAndGet();
        return new Response() {
            private boolean closed;

            @Override
            public int getStatusCode() {
                return status;
            }

            @Override
            public Map<String, List<String>> getHeaders() {
                return Collections.emptyMap();
            }

            @Override
            public InputStream getBody() {
                return body();
            }

            @Override
            public synchronized void close() {
                if (!closed) {
                    closed = true;
                    openResponses.decrementAndGet();
                }
            }
        };
    }

    @Override
    public void close() {
    }
}
