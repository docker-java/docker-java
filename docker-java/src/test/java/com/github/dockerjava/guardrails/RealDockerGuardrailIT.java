package com.github.dockerjava.guardrails;

import com.github.dockerjava.api.command.BuildImageCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.cmd.CmdIT;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * Formats that only Docker itself can tell us about.
 */
public class RealDockerGuardrailIT extends CmdIT {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    /**
     * Options change what the daemon prints, and we find the image in what it prints.
     */
    @Test
    public void everyBuildReportsItsImage() throws Exception {
        File directory = temporaryFolder.newFolder();
        FileUtils.write(new File(directory, "Dockerfile"), "FROM scratch\nLABEL id=" + UUID.randomUUID() + "\n", UTF_8);
        for (Method option : Samples.setters(BuildImageCmd.class)) {
            if (option.getParameterTypes()[0] != Boolean.class) {
                continue;
            }
            for (boolean value : new boolean[] {true, false}) {
                String tag = "guardrails/" + UUID.randomUUID();
                BuildImageCmd command = dockerRule.getClient().buildImageCmd(directory).withTags(Collections.singleton(tag));
                Commands.invoke(option, command, value);
                try {
                    String imageId = command.start().awaitImageId(1, TimeUnit.MINUTES);
                    assertNotNull(option + " " + value, dockerRule.getClient().inspectImageCmd(imageId).exec().getId());
                } finally {
                    try {
                        dockerRule.getClient().removeImageCmd(tag).withForce(true).exec();
                    } catch (NotFoundException e) {
                        // The build failed.
                    }
                }
            }
        }
    }

    @Test
    public void contextsOfTheDockerCliAreUnderstood() throws Exception {
        File certificates = new File("../etc/certs");
        File config = temporaryFolder.newFolder();
        docker(config, "context", "create", "plain", "--docker", "host=tcp://plain:2375");
        docker(config, "context", "create", "secure", "--docker", "host=tcp://secure:2376"
            + ",ca=" + new File(certificates, "ca.pem") + ",cert=" + new File(certificates, "cert.pem")
            + ",key=" + new File(certificates, "key.pem"));

        docker(config, "context", "use", "plain");
        DefaultDockerClientConfig plain = config(config).build();
        assertEquals("tcp://plain:2375", plain.getDockerHost().toString());
        assertNull(plain.getSSLConfig());

        docker(config, "context", "use", "secure");
        DefaultDockerClientConfig secure = config(config).build();
        assertEquals("tcp://secure:2376", secure.getDockerHost().toString());
        assertNotNull(secure.getSSLConfig());

        assertEquals("tcp://plain:2375", config(config).withDockerContext("plain").build().getDockerHost().toString());
    }

    private static DefaultDockerClientConfig.Builder config(File directory) {
        return new DefaultDockerClientConfig.Builder().withDockerConfig(directory.getPath());
    }

    private static void docker(File config, String... arguments) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder("docker", "--config", config.getPath()).redirectErrorStream(true);
        builder.command().addAll(Arrays.asList(arguments));
        // These take precedence over the configuration.
        builder.environment().keySet().removeAll(Arrays.asList("DOCKER_HOST", "DOCKER_CONTEXT"));
        Process process = builder.start();
        String output = IOUtils.toString(process.getInputStream(), UTF_8);
        assertFalse("docker " + String.join(" ", arguments) + ": " + output, process.waitFor() != 0);
    }
}
