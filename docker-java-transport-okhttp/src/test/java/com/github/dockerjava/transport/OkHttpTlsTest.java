package com.github.dockerjava.transport;

import com.github.dockerjava.okhttp.OkDockerHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.junit.Test;

import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class OkHttpTlsTest {

    @Test
    public void acceptsTrustedCertificateForDockerHost() throws Exception {
        assertThat(ping("127.0.0.1")).isEqualTo(200);
    }

    @Test
    public void rejectsTrustedCertificateForAnotherHost() {
        assertThatThrownBy(() -> ping("other.example"))
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(SSLPeerUnverifiedException.class);
    }

    private int ping(String subjectAltName) throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder()
            .addSubjectAlternativeName(subjectAltName)
            .build();
        HandshakeCertificates serverTls = new HandshakeCertificates.Builder()
            .heldCertificate(certificate)
            .build();
        HandshakeCertificates clientTls = new HandshakeCertificates.Builder()
            .addTrustedCertificate(certificate.certificate())
            .build();

        try (MockWebServer server = new MockWebServer()) {
            server.useHttps(serverTls.sslSocketFactory(), false);
            server.start(InetAddress.getByName("127.0.0.1"), 0);
            server.enqueue(new MockResponse().setBody("OK"));
            DockerHttpClient.Request request = DockerHttpClient.Request.builder()
                .method(DockerHttpClient.Request.Method.GET)
                .path("/_ping")
                .build();
            try (DockerHttpClient client = new OkDockerHttpClient.Builder()
                .dockerHost(URI.create("tcp://127.0.0.1:" + server.getPort()))
                .sslConfig(clientTls::sslContext)
                .build();
                DockerHttpClient.Response response = client.execute(request)) {
                return response.getStatusCode();
            }
        }
    }
}
