package com.github.dockerjava.httpclient5;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Building the client constructs the pooling connection manager. This used to
 * call a {@code PoolingHttpClientConnectionManager} constructor that was
 * removed in HttpClient 5.7, so building the client failed with
 * {@link NoSuchMethodError} when a newer HttpClient was on the classpath.
 * No connection is opened here, so no Docker daemon is needed.
 */
class ApacheDockerHttpClientTest {

    @Test
    void buildsClient() throws Exception {
        try (ApacheDockerHttpClient client = new ApacheDockerHttpClient.Builder()
            .dockerHost(URI.create("tcp://localhost:2375"))
            .build()) {
            assertNotNull(client);
        }
    }
}
