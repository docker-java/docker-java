package com.github.dockerjava.core.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.command.UpdateContainerCmd;
import com.github.dockerjava.api.model.DockerObjectAccessor;
import com.github.dockerjava.api.model.RestartPolicy;
import com.github.dockerjava.test.serdes.JSONTestHelper;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class UpdateContainerCmdImplTest {

    private final ObjectMapper mapper = JSONTestHelper.getMapper();
    private final UpdateContainerCmd command = new UpdateContainerCmdImpl(cmd -> null, "container-id");

    @Test
    public void serializesNoRestartWithoutChangingTheModel() throws Exception {
        RestartPolicy policy = RestartPolicy.noRestart();
        DockerObjectAccessor.overrideRawValue(policy, "ExtraField", "kept");
        command.withRestartPolicy(policy);

        JsonNode request = mapper.readTree(mapper.writeValueAsString(command));
        JsonNode restartPolicy = request.path("RestartPolicy");
        assertEquals("no", restartPolicy.path("Name").asText());
        assertEquals(0, restartPolicy.path("MaximumRetryCount").asInt(-1));
        assertEquals("kept", restartPolicy.path("ExtraField").asText());
        assertEquals("", command.getRestartPolicy().getName());
    }

    @Test
    public void preservesAnExplicitRawPolicyName() throws Exception {
        RestartPolicy policy = RestartPolicy.noRestart();
        DockerObjectAccessor.overrideRawValue(policy, "Name", "always");
        command.withRestartPolicy(policy);

        JsonNode request = mapper.readTree(mapper.writeValueAsString(command));
        assertEquals("always", request.path("RestartPolicy").path("Name").asText());
    }

    @Test
    public void preservesRetryCountWhenSerializingOnFailure() throws Exception {
        command.withRestartPolicy(RestartPolicy.onFailureRestart(3));

        JsonNode request = mapper.readTree(mapper.writeValueAsString(command));
        JsonNode restartPolicy = request.path("RestartPolicy");
        assertEquals("on-failure", restartPolicy.path("Name").asText());
        assertEquals(3, restartPolicy.path("MaximumRetryCount").asInt(-1));
    }

    @Test
    public void leavesAnUnsetRestartPolicyUnspecified() throws Exception {
        command.withCpuShares(512);

        JsonNode request = mapper.readTree(mapper.writeValueAsString(command));
        JsonNode restartPolicy = request.path("RestartPolicy");
        assertTrue(restartPolicy.isNull() || restartPolicy.isMissingNode());
    }
}
