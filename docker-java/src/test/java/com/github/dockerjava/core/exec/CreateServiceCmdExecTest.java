package com.github.dockerjava.core.exec;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.ContainerSpec;
import com.github.dockerjava.api.model.ServiceSpec;
import com.github.dockerjava.api.model.TaskSpec;
import com.github.dockerjava.core.DefaultDockerClientConfig;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CreateServiceCmdExecTest {

    private final DockerHttpClient httpClient = mock(DockerHttpClient.class);

    private static final ServiceSpec SERVICE = new ServiceSpec()
        .withTaskTemplate(new TaskSpec().withContainerSpec(new ContainerSpec().withImage("registry.example.com/image")));

    @Test
    public void usesTheConfiguredCredentials() {
        client().createServiceCmd(SERVICE).exec();

        assertThat(sentCredentials(), containsString("from the configuration"));
    }

    @Test
    public void prefersTheCredentialsOfTheCommand() {
        client().createServiceCmd(SERVICE).withAuthConfig(new AuthConfig().withPassword("from the command")).exec();

        assertThat(sentCredentials(), containsString("from the command"));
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
        DockerHttpClient.Response response = mock(DockerHttpClient.Response.class);
        when(response.getStatusCode()).thenReturn(200);
        when(response.getHeaders()).thenReturn(Collections.emptyMap());
        when(response.getBody()).thenReturn(new ByteArrayInputStream("{}".getBytes(UTF_8)));
        when(httpClient.execute(any())).thenReturn(response);
        return DockerClientImpl.getInstance(DefaultDockerClientConfig.createDefaultConfigBuilder()
            .withRegistryUsername("user")
            .withRegistryPassword("from the configuration")
            .withRegistryUrl("https://registry.example.com")
            .build(), httpClient);
    }
}
