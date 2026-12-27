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

    private static File jar(String module) {
        File[] jars = new File("../" + module + "/target").listFiles((directory, name) ->
            name.startsWith(module) && name.endsWith(".jar") && !name.matches(".*-(sources|javadoc|tests)\\.jar"));
        assertTrue("Build " + module + " first", jars != null && jars.length == 1);
        return jars[0];
    }
}
