package com.github.dockerjava.guardrails;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.junit.category.Integration;
import com.github.dockerjava.transport.DockerHttpClient;
import com.github.dockerjava.transport.SSLConfig;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.DataInputStream;
import java.io.File;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Checks the JAR files that we publish. They exist once Maven has packaged the other modules, as {@code verify} does.
 */
@Category(Integration.class)
public class PackagingGuardrailIT {

    private static final int JAVA_8 = 52;

    /**
     * Whatever is not relocated clashes with the version that a user has.
     */
    @Test
    public void zerodepKeepsItsContentToItself() throws Exception {
        Set<String> problems = new TreeSet<>();
        try (JarFile jar = new JarFile(jar("docker-java-transport-zerodep"))) {
            for (JarEntry entry : Collections.list(jar.entries())) {
                String name = entry.getName();
                if (!entry.isDirectory() && !name.startsWith("com/github/dockerjava/zerodep/") && !name.startsWith("META-INF/")) {
                    problems.add(name);
                }
            }
        }
        Baseline.assertMatches("zerodep", problems);
    }

    /**
     * Classes that got lost or were relocated to the wrong place are only missed at runtime.
     */
    @Test
    public void zerodepWorksOnItsOwn() throws Exception {
        URL[] urls = {jar("docker-java-transport-zerodep").toURI().toURL()};
        try (URLClassLoader loader = new URLClassLoader(urls, getClass().getClassLoader())) {
            Class<?> type = loader.loadClass("com.github.dockerjava.zerodep.ZerodepDockerHttpClient$Builder");
            for (FakeDaemon.Endpoint endpoint : FakeDaemon.Endpoint.values()) {
                try (FakeDaemon daemon = new FakeDaemon(endpoint, (request, in, out) -> {
                    FakeDaemon.respond(out, 200, "application/json", "{\"ID\":\"42\"}".getBytes(UTF_8));
                    return true;
                })) {
                    DockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder()
                        .withDockerHost(daemon.uri().toString())
                        .withDockerTlsVerify(endpoint == FakeDaemon.Endpoint.TLS)
                        .withDockerCertPath(Certificates.DIRECTORY.getPath())
                        .build();
                    Object builder = type.getConstructor().newInstance();
                    type.getMethod("dockerHost", URI.class).invoke(builder, config.getDockerHost());
                    type.getMethod("sslConfig", SSLConfig.class).invoke(builder, config.getSSLConfig());
                    DockerHttpClient httpClient = (DockerHttpClient) type.getMethod("build").invoke(builder);
                    try (DockerClient client = DockerClientImpl.getInstance(config, httpClient)) {
                        assertEquals("42", client.infoCmd().exec().getId());
                    }
                }
            }
        }
    }

    @Test
    public void everythingRunsOnJava8() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (File module : new File("..").listFiles(it -> it.getName().startsWith("docker-java") && new File(it, "src/main/java").exists())) {
            try (JarFile jar = new JarFile(jar(module.getName()))) {
                for (JarEntry entry : Collections.list(jar.entries())) {
                    if (!entry.getName().endsWith(".class") || entry.getName().startsWith("META-INF/versions/")) {
                        continue;
                    }
                    try (DataInputStream in = new DataInputStream(jar.getInputStream(entry))) {
                        assertEquals(0xCAFEBABE, in.readInt());
                        in.readUnsignedShort();
                        if (in.readUnsignedShort() > JAVA_8) {
                            problems.add(module.getName() + ": " + entry.getName());
                        }
                    }
                }
            }
        }
        assertEquals(Collections.emptySet(), problems);
    }

    /**
     * japicmp finds no differences, and doesn't complain, when it can't find the old version.
     */
    @Test
    public void everyModuleIsComparedWithARelease() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (File module : new File("..").listFiles(it -> it.getName().startsWith("docker-java-") && new File(it, "src/main/java").exists())) {
            // Not released.
            if (module.getName().equals("docker-java-transport-tck")) {
                continue;
            }
            File report = new File(module, "target/japicmp/japicmp.xml");
            assertTrue("Build " + module.getName() + " first, up to the phase verify", report.exists());
            String version = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(report)
                .getDocumentElement().getAttribute("oldVersion");
            if (!version.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) {
                problems.add(module.getName() + " is compared with " + version);
            }
        }
        Baseline.assertMatches("compatibility", problems);
    }

    private static File jar(String module) {
        File[] jars = new File("../" + module + "/target").listFiles((directory, name) ->
            name.startsWith(module) && name.endsWith(".jar") && !name.matches(".*-(sources|javadoc|tests)\\.jar"));
        assertTrue("Build " + module + " first", jars != null && jars.length == 1);
        return jars[0];
    }
}
