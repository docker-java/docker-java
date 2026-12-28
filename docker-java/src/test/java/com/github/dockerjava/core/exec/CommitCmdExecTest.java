package com.github.dockerjava.core.exec;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.transport.DockerHttpClient;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.util.Collections;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CommitCmdExecTest {

    private final DockerHttpClient httpClient = mock(DockerHttpClient.class);

    @Test
    public void sendsTheMessage() {
        client().commitCmd("container").withMessage("why").exec();

        assertThat(sentRequest().path(), containsString("comment=why"));
    }

    @Test
    public void canLeaveTheContainerRunning() {
        client().commitCmd("container").withPause(false).exec();

        assertThat(sentRequest().path(), containsString("pause=false"));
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
        when(response.getBody()).thenReturn(new ByteArrayInputStream("{\"Id\":\"42\"}".getBytes(UTF_8)));
        when(httpClient.execute(any())).thenReturn(response);
        return DockerClientImpl.getInstance(DefaultDockerClientConfig.createDefaultConfigBuilder().build(), httpClient);
    }
}
