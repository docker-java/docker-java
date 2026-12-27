package com.github.dockerjava.core.exec;

import com.fasterxml.jackson.core.type.TypeReference;
import com.github.dockerjava.api.command.CreateServiceCmd;
import com.github.dockerjava.api.command.CreateServiceResponse;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.ContainerSpec;
import com.github.dockerjava.api.model.TaskSpec;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.InvocationBuilder;
import com.github.dockerjava.core.MediaType;
import com.github.dockerjava.core.WebTarget;
import com.github.dockerjava.core.exception.InvalidRepositoryNameException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.CheckForNull;

public class CreateServiceCmdExec extends AbstrSyncDockerCmdExec<CreateServiceCmd, CreateServiceResponse>
        implements CreateServiceCmd.Exec {

    private static final Logger LOGGER = LoggerFactory.getLogger(CreateServiceCmdExec.class);

    private final DockerClientConfig dockerClientConfig;

    public CreateServiceCmdExec(WebTarget baseResource, DockerClientConfig dockerClientConfig) {
        super(baseResource, dockerClientConfig);
        this.dockerClientConfig = dockerClientConfig;
    }

    @Override
    protected CreateServiceResponse execute(CreateServiceCmd command) {
        WebTarget webResource = getBaseResource().path("/services/create");

        LOGGER.trace("POST: {} ", webResource);

        InvocationBuilder builder = resourceWithOptionalAuthConfig(authConfig(command), webResource.request())
                .accept(MediaType.APPLICATION_JSON);

        return builder.post(command.getServiceSpec(), new TypeReference<CreateServiceResponse>() {
        });
    }

    @CheckForNull
    private AuthConfig authConfig(CreateServiceCmd command) {
        if (command.getAuthConfig() != null) {
            return command.getAuthConfig();
        }
        TaskSpec task = command.getServiceSpec().getTaskTemplate();
        ContainerSpec container = task != null ? task.getContainerSpec() : null;
        if (container == null || container.getImage() == null) {
            return null;
        }
        try {
            return dockerClientConfig.effectiveAuthConfig(container.getImage());
        } catch (InvalidRepositoryNameException e) {
            LOGGER.debug("No credentials for {}", container.getImage(), e);
            // Docker decides which names are valid
            return null;
        }
    }
}
