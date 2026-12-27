package com.github.dockerjava.core.exec;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.ContainerSpec;
import com.github.dockerjava.api.model.ServiceSpec;
import com.github.dockerjava.api.model.TaskSpec;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientConfigDelegate;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.core.DockerConfigFile;
import com.github.dockerjava.core.NameParser;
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
    public void usesTheConfiguredCredentials() {
        client().createServiceCmd(service("registry.example.com/image")).exec();

        assertThat(sentCredentials(), containsString("from the configuration"));
    }

    @Test
    public void prefersTheCredentialsOfTheCommand() {
        client().createServiceCmd(service("registry.example.com/image")).withAuthConfig(new AuthConfig().withPassword("from the command")).exec();

        assertThat(sentCredentials(), containsString("from the command"));
    }

    @Test
    public void looksForCredentialsWhenTheServiceIsComplete() {
        DockerConfigFile dockerConfigFile = new DockerConfigFile();
        dockerConfigFile.getAuths().put("one.example.com", new AuthConfig().withPassword("one"));
        dockerConfigFile.getAuths().put("two.example.com", new AuthConfig().withPassword("two"));

        client(dockerConfigFile).createServiceCmd(service("one.example.com/image")).withServiceSpec(service("two.example.com/image")).exec();

        assertThat(sentCredentials(), containsString("two"));
    }

    @Test
    public void leavesInvalidNamesToDocker() {
        client(new DockerConfigFile()).createServiceCmd(service("registry.example.com/IMAGE")).exec();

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
        return client(DefaultDockerClientConfig.createDefaultConfigBuilder()
            .withRegistryUsername("user")
            .withRegistryPassword("from the configuration")
            .withRegistryUrl("https://registry.example.com")
            .build());
    }

    private DockerClient client(DockerConfigFile dockerConfigFile) {
        DockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder().withRegistryPassword(null).build();
        return client(new DockerClientConfigDelegate(config) {
            @Override
            public AuthConfig effectiveAuthConfig(String imageName) {
                return dockerConfigFile.resolveAuthConfig(NameParser.resolveRepositoryName(imageName).hostname);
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
