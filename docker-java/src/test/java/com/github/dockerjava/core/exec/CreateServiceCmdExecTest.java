package com.github.dockerjava.core.exec;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.AuthConfigurations;
import com.github.dockerjava.api.model.ContainerSpec;
import com.github.dockerjava.api.model.ServiceSpec;
import com.github.dockerjava.api.model.TaskSpec;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientConfigDelegate;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.transport.DockerHttpClient;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.util.Base64;
import java.util.Collections;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CreateServiceCmdExecTest {

    private final DockerHttpClient httpClient = mock(DockerHttpClient.class);

    @Test
    public void sendsNoCredentialsByDefault() {
        client().createServiceCmd(service("registry.example.com/image")).exec();

        assertNoCredentials();
    }

    @Test
    public void sendsTheCredentialsForTheRegistryOfTheImage() {
        client().createServiceCmd(service("registry.example.com/image:tag")).withRegistryAuth(true).exec();

        assertThat(sentCredentials(), containsString("for example.com"));
    }

    @Test
    public void sendsTheCredentialsForDockerHub() {
        client().createServiceCmd(service("docker.io/user/image")).withRegistryAuth(true).exec();

        assertThat(sentCredentials(), containsString("for Docker Hub"));
    }

    @Test
    public void sendsTheCredentialsForImagesWithoutRegistry() {
        client().createServiceCmd(service("nginx:latest")).withRegistryAuth(true).exec();

        assertThat(sentCredentials(), containsString("for Docker Hub"));
    }

    @Test
    public void sendsTheCredentialsForImagesWithDigest() {
        client().createServiceCmd(service("registry.example.com/image:tag@sha256:0123")).withRegistryAuth(true).exec();

        assertThat(sentCredentials(), containsString("for example.com"));
    }

    @Test
    public void doesNotSendCredentialsToOtherRegistries() {
        client().createServiceCmd(service("registry.example.org/image")).withRegistryAuth(true).exec();

        assertNoCredentials();
    }

    @Test
    public void doesNotSendDockerHubCredentialsToUppercaseRegistries() {
        client().createServiceCmd(service("REGISTRY/team/image")).withRegistryAuth(true).exec();

        assertNoCredentials();
    }

    @Test
    public void worksWithoutConfiguredCredentials() {
        DockerClientConfig config = new DockerClientConfigDelegate(DefaultDockerClientConfig.createDefaultConfigBuilder().build()) {
            @Override
            public AuthConfigurations getAuthConfigurations() {
                return null;
            }
        };
        client(config).createServiceCmd(service("registry.example.com/image")).withRegistryAuth(true).exec();

        assertNoCredentials();
    }

    @Test
    public void doesNotSendRegistryUsernameToOtherRegistries() {
        DockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder()
            .withDockerConfig("/does/not/exist")
            .withRegistryUsername("user")
            .withRegistryPassword("password")
            .withRegistryUrl("https://registry.example.com")
            .build();
        client(config).createServiceCmd(service("registry.example.org/image")).withRegistryAuth(true).exec();

        assertNoCredentials();
    }

    @Test
    public void sendsRegistryUsernameToItsRegistry() {
        DockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder()
            .withDockerConfig("/does/not/exist")
            .withRegistryUsername("user")
            .withRegistryPassword("password")
            .withRegistryUrl("https://registry.example.com")
            .build();
        client(config).createServiceCmd(service("registry.example.com/image")).withRegistryAuth(true).exec();

        assertThat(sentCredentials(), containsString("user"));
    }

    @Test
    public void prefersTheCredentialsOfTheCommand() {
        client().createServiceCmd(service("registry.example.com/image"))
            .withRegistryAuth(true)
            .withAuthConfig(new AuthConfig().withPassword("from the command"))
            .exec();

        assertThat(sentCredentials(), containsString("from the command"));
    }

    @Test
    public void looksForCredentialsWhenTheServiceIsComplete() {
        client().createServiceCmd(service("registry.example.org/image"))
            .withRegistryAuth(true)
            .withServiceSpec(service("registry.example.com/image"))
            .exec();

        assertThat(sentCredentials(), containsString("for example.com"));
    }

    @Test
    public void leavesInvalidNamesToDocker() {
        client().createServiceCmd(service("registry.example.com/IMAGE")).withRegistryAuth(true).exec();

        assertNoCredentials();
    }

    private void assertNoCredentials() {
        assertThat(sentRequest().headers(), not(hasKey("X-Registry-Auth")));
    }

    private static ServiceSpec service(String image) {
        return new ServiceSpec().withTaskTemplate(new TaskSpec().withContainerSpec(new ContainerSpec().withImage(image)));
    }

    private String sentCredentials() {
        return new String(Base64.getUrlDecoder().decode(sentRequest().headers().get("X-Registry-Auth")), UTF_8);
    }

    private DockerHttpClient.Request sentRequest() {
        ArgumentCaptor<DockerHttpClient.Request> request = ArgumentCaptor.forClass(DockerHttpClient.Request.class);
        verify(httpClient).execute(request.capture());
        return request.getValue();
    }

    private DockerClient client() {
        AuthConfigurations authConfigurations = new AuthConfigurations();
        authConfigurations.addConfig(new AuthConfig().withRegistryAddress("https://registry.example.com").withPassword("for example.com"));
        authConfigurations.addConfig(new AuthConfig().withPassword("for Docker Hub"));
        return client(new DockerClientConfigDelegate(DefaultDockerClientConfig.createDefaultConfigBuilder().build()) {
            @Override
            public AuthConfigurations getAuthConfigurations() {
                return authConfigurations;
            }
        });
    }

    private DockerClient client(DockerClientConfig config) {
        DockerHttpClient.Response response = mock(DockerHttpClient.Response.class);
        when(response.getStatusCode()).thenReturn(200);
        when(response.getHeaders()).thenReturn(Collections.emptyMap());
        when(response.getBody()).thenReturn(new ByteArrayInputStream("{}".getBytes(UTF_8)));
        when(httpClient.execute(any())).thenReturn(response);
        return DockerClientImpl.getInstance(config, httpClient);
    }
}
