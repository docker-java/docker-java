package com.github.dockerjava.guardrails;

import com.github.dockerjava.junit.category.Integration;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import java.io.DataInputStream;
import java.io.File;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Checks the JAR files that we publish. They exist once Maven has packaged the other modules, as {@code verify} does.
 */
@Category(Integration.class)
public class PackagingGuardrailIT {

    private static final int JAVA_8 = 52;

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
        String baseline = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new File("../pom.xml"))
            .getElementsByTagName("japicmp.baseline").item(0).getTextContent().trim();
        assertTrue("Expected a released baseline, got " + baseline,
            baseline.matches("[0-9]+\\.[0-9]+\\.[0-9]+(-.+)?") && !baseline.endsWith("-SNAPSHOT"));
        Set<String> problems = new TreeSet<>();
        for (File module : new File("..").listFiles(it -> it.getName().startsWith("docker-java") && new File(it, "src/main/java").exists())) {
            // Not released.
            if (module.getName().equals("docker-java-transport-tck")) {
                continue;
            }
            File report = new File(module, "target/japicmp/japicmp.xml");
            assertTrue("Build " + module.getName() + " first", report.exists());
            String version = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(report)
                .getDocumentElement().getAttribute("oldVersion");
            if (!baseline.equals(version)) {
                problems.add(module.getName() + " expected " + baseline + ", compared with " + version);
            }
        }
        assertEquals(Collections.emptySet(), problems);
    }

    private static File jar(String module) {
        File[] jars = new File("../" + module + "/target").listFiles((directory, name) ->
            name.startsWith(module) && name.endsWith(".jar") && !name.matches(".*-(sources|javadoc|tests)\\.jar"));
        assertTrue("Build " + module + " first", jars != null && jars.length == 1);
        return jars[0];
    }
}
