package com.github.dockerjava.core.command;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.DockerCmdSyncExec;
import com.github.dockerjava.api.model.ContainerNetwork;

import java.util.Objects;

public class ConnectToNetworkCmdImpl extends AbstrDockerCmd<ConnectToNetworkCmd, Void> implements ConnectToNetworkCmd {

    @JsonIgnore
    private String networkId;

    @JsonProperty("Container")
    private String containerId;

    @JsonProperty("EndpointConfig")
    private ContainerNetwork endpointConfig;

    public ConnectToNetworkCmdImpl(DockerCmdSyncExec<ConnectToNetworkCmd, Void> execution) {
        super(execution);
    }

    @Override
    public String getNetworkId() {
        return networkId;
    }

    @Override
    public String getContainerId() {
        return containerId;
    }

    @Override
    public ContainerNetwork getContainerConfig() {
        return endpointConfig;
    }

    @Override
    public ConnectToNetworkCmd withNetworkId(String networkId) {
        this.networkId = Objects.requireNonNull(networkId, "networkId was not specified");
        return this;
    }

    @Override
    public ConnectToNetworkCmd withContainerId(String containerId) {
        this.containerId = Objects.requireNonNull(containerId, "containerId was not specified");
        return this;
    }

    @Override
    public ConnectToNetworkCmd withContainerNetwork(ContainerNetwork endpointConfig) {
        this.endpointConfig = endpointConfig;
        return this;
    }
}
