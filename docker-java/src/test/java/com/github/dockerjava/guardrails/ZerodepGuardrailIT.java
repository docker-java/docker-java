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
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import javax.xml.parsers.DocumentBuilderFactory;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Checks the zerodep JAR. It exists once Maven has packaged that module, as {@code verify} does.
 */
@Category(Integration.class)
public class ZerodepGuardrailIT {

    /**
     * Whatever is not relocated clashes with the version that a user has.
     */
    @Test
    public void keepsItsContentToItself() throws Exception {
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
    @Test(timeout = 180_000)
    public void worksOnItsOwn() throws Exception {
        try (URLClassLoader loader = new URLClassLoader(consumerClassPath(), new SharedTypes())) {
            Class<?> type = loader.loadClass("com.github.dockerjava.zerodep.ZerodepDockerHttpClient$Builder");
            for (FakeDaemon.Endpoint endpoint : FakeDaemon.Endpoint.available()) {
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

    /**
     * The class path that users get when they only depend on zerodep, going by the POM that we publish.
     */
    private static URL[] consumerClassPath() throws Exception {
        List<URL> classPath = new ArrayList<>();
        classPath.add(jar("docker-java-transport-zerodep").toURI().toURL());
        NodeList dependencies = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(new File("../docker-java-transport-zerodep/dependency-reduced-pom.xml"))
            .getElementsByTagName("dependency");
        for (int i = 0; i < dependencies.getLength(); i++) {
            Element dependency = (Element) dependencies.item(i);
            NodeList scope = dependency.getElementsByTagName("scope");
            NodeList optional = dependency.getElementsByTagName("optional");
            if (scope.getLength() > 0 && !scope.item(0).getTextContent().matches("compile|runtime")
                || optional.getLength() > 0 && optional.item(0).getTextContent().equals("true")) {
                continue;
            }
            String artifact = dependency.getElementsByTagName("artifactId").item(0).getTextContent();
            String entry = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(it -> it.replace(File.separatorChar, '/').matches(".*/" + artifact + "(-[0-9][^/]*\\.jar|/target/classes/?)"))
                .findFirst()
                .orElseThrow(() -> new AssertionError(artifact + " is not on the class path"));
            classPath.add(new File(entry).toURI().toURL());
        }
        return classPath.toArray(new URL[0]);
    }

    /**
     * Has the JDK, and of our class path only the types that the test needs to talk to zerodep.
     */
    private static final class SharedTypes extends ClassLoader {

        SharedTypes() {
            super(ClassLoader.getSystemClassLoader().getParent());
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (name.equals(SSLConfig.class.getName()) || name.startsWith(DockerHttpClient.class.getName())) {
                return Class.forName(name, false, ZerodepGuardrailIT.class.getClassLoader());
            }
            throw new ClassNotFoundException(name);
        }
    }

    private static File jar(String module) {
        File[] jars = new File("../" + module + "/target").listFiles((directory, name) ->
            name.startsWith(module) && name.endsWith(".jar") && !name.matches(".*-(sources|javadoc|tests)\\.jar"));
        assertTrue("Build " + module + " first", jars != null && jars.length == 1);
        return jars[0];
    }
}
