package com.github.dockerjava.api.model;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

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
}
