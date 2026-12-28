package com.github.dockerjava.api.command;

import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.ServiceSpec;

import javax.annotation.CheckForNull;

/**
 * Command to create a new service
 *
 * @since {@link RemoteApiVersion#VERSION_1_24}
 */
public interface CreateServiceCmd extends SyncDockerCmd<CreateServiceResponse> {

    @CheckForNull
    ServiceSpec getServiceSpec();

    @CheckForNull
    AuthConfig getAuthConfig();

    /**
     * @see #withRegistryAuth(boolean)
     */
    default boolean hasRegistryAuth() {
        return false;
    }

    CreateServiceCmd withServiceSpec(ServiceSpec serviceSpec);

    CreateServiceCmd withAuthConfig(AuthConfig authConfig);

    /**
     * Sends the configured credentials for the registry of the image to the nodes of the swarm, like
     * {@code docker service create --with-registry-auth}. Credentials for other registries are never sent.
     * {@link #withAuthConfig(AuthConfig)} takes precedence.
     *
     * @param registryAuth
     *            whether to send them, false by default
     */
    default CreateServiceCmd withRegistryAuth(boolean registryAuth) {
        throw new UnsupportedOperationException();
    }

    /**
     * @throws ConflictException
     *             Named service already exists
     */
    @Override
    CreateServiceResponse exec() throws ConflictException;

    interface Exec extends DockerCmdSyncExec<CreateServiceCmd, CreateServiceResponse> {
    }

}
