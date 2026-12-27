package com.github.dockerjava.guardrails;

import com.github.dockerjava.transport.DockerHttpClient;
import org.apache.commons.io.IOUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A daemon that gives the same answer to everything and remembers what it was asked.
 */
class RecordingDockerHttpClient implements DockerHttpClient {

    static final class Recorded {
        final String method;
        final String path;
        final Map<String, TreeSet<String>> query = new TreeMap<>();
        final Map<String, String> headers;
        final byte[] body;
        final byte[] jsonBody;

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
            InputStream input = request.hijackedInput() != null ? request.hijackedInput() : request.body();
            body = input == null ? new byte[0] : IOUtils.toByteArray(input);
        }

        @Override
        public String toString() {
            return method + " " + path + " " + query + " " + headers + " " + new String(body, StandardCharsets.ISO_8859_1);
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
        Recorded recorded = requests.poll(10, TimeUnit.SECONDS);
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
