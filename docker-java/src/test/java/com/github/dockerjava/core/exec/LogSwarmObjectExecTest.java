package com.github.dockerjava.core.exec;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.transport.DockerHttpClient;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.util.Collections;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class LogSwarmObjectExecTest {

    private final DockerHttpClient httpClient = mock(DockerHttpClient.class);

    @Test
    public void asksForDetailsOfAService() throws Exception {
        client().logServiceCmd("service").withDetails(true).exec(new ResultCallback.Adapter<Frame>()).awaitCompletion();

        assertThat(sentRequest().path(), allOf(containsString("/services/service/logs"), containsString("details=true")));
    }

    @Test
    public void asksForDetailsOfATask() throws Exception {
        client().logTaskCmd("task").withDetails(true).exec(new ResultCallback.Adapter<Frame>()).awaitCompletion();

        assertThat(sentRequest().path(), allOf(containsString("/tasks/task/logs"), containsString("details=true")));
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
        when(response.getBody()).thenReturn(new ByteArrayInputStream("".getBytes(UTF_8)));
        when(httpClient.execute(any())).thenReturn(response);
        return DockerClientImpl.getInstance(DefaultDockerClientConfig.createDefaultConfigBuilder().build(), httpClient);
    }
}
