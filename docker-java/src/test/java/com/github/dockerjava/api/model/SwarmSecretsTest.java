package com.github.dockerjava.api.model;

import com.github.dockerjava.api.command.JoinSwarmCmd;
import com.github.dockerjava.core.command.JoinSwarmCmdImpl;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SwarmSecretsTest {

    @Test
    public void secretIsNotLogged() {
        assertEquals("SecretSpec(name=password, labels=null)",
            new SecretSpec().withName("password").withData("secret").toString());
    }

    @Test
    public void joinTokensAreNotLogged() {
        assertEquals("SwarmJoinTokens()",
            new SwarmJoinTokens().withWorker("secret").withManager("secret").toString());
    }

    /**
     * Every command is logged when it is executed.
     */
    @Test
    public void joinTokenIsNotLoggedWithTheCommand() {
        JoinSwarmCmd command = new JoinSwarmCmdImpl(it -> null)
            .withRemoteAddrs(Collections.singletonList("manager:2377"))
            .withJoinToken("secret");
        assertTrue(command.toString().contains("manager:2377"));
        assertFalse(command.toString().contains("secret"));
    }
}
