package com.github.dockerjava.core.command;

import org.junit.Test;
import org.junit.function.ThrowingRunnable;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class NullResourceIdTest {

    @Test
    public void removeNetworkRejectsNullNetworkId() {
        assertNotSpecified("networkId", () -> new RemoveNetworkCmdImpl(cmd -> null, null));
        assertNotSpecified("networkId", () -> new RemoveNetworkCmdImpl(cmd -> null, "network-id").withNetworkId(null));
    }

    @Test
    public void inspectNetworkRejectsNullNetworkId() {
        assertNotSpecified("networkId", () -> new InpectNetworkCmdImpl(cmd -> null).withNetworkId(null));
    }

    @Test
    public void connectToNetworkRejectsNullNetworkId() {
        assertNotSpecified("networkId", () -> new ConnectToNetworkCmdImpl(cmd -> null).withNetworkId(null));
    }

    @Test
    public void connectToNetworkRejectsNullContainerId() {
        assertNotSpecified("containerId", () -> new ConnectToNetworkCmdImpl(cmd -> null).withContainerId(null));
    }

    @Test
    public void disconnectFromNetworkRejectsNullNetworkId() {
        assertNotSpecified("networkId", () -> new DisconnectFromNetworkCmdImpl(cmd -> null).withNetworkId(null));
    }

    @Test
    public void disconnectFromNetworkRejectsNullContainerId() {
        assertNotSpecified("containerId", () -> new DisconnectFromNetworkCmdImpl(cmd -> null).withContainerId(null));
    }

    @Test
    public void updateContainerRejectsNullContainerId() {
        assertNotSpecified("containerId", () -> new UpdateContainerCmdImpl(cmd -> null, null));
        assertNotSpecified("containerId", () -> new UpdateContainerCmdImpl(cmd -> null, "container-id").withContainerId(null));
    }

    private static void assertNotSpecified(String parameter, ThrowingRunnable runnable) {
        NullPointerException e = assertThrows(NullPointerException.class, runnable);
        assertEquals(parameter + " was not specified", e.getMessage());
    }
}
