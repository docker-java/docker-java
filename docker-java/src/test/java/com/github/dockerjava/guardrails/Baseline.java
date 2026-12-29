package com.github.dockerjava.guardrails;

import org.apache.commons.io.IOUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.Assert.fail;

/**
 * Deviations that existed when a guardrail was introduced, one per line. New ones fail the build, and so do lines that
 * no longer apply. The list can therefore only shrink, unless somebody adds to it in a reviewed change.
 */
final class Baseline {

    /**
     * Ends lines that only apply where Java has no Unix sockets of its own. Even there they don't apply all the time,
     * because the garbage collector sometimes closes what we forgot.
     */
    private static final String OLD_JAVA = " (before Java 16)";

    private Baseline() {
    }

    private static boolean isOldJava() {
        try {
            Class.forName("java.net.UnixDomainSocketAddress");
            return false;
        } catch (ClassNotFoundException e) {
            return true;
        }
    }

    /**
     * @return the known problems, and whether each of them always occurs
     */
    private static Map<String, Boolean> read(String name) {
        Map<String, Boolean> known = new TreeMap<>();
        try (InputStream in = Baseline.class.getResourceAsStream("/" + path(name))) {
            for (String line : IOUtils.readLines(in, StandardCharsets.UTF_8)) {
                if (line.trim().isEmpty() || line.startsWith("#") || line.endsWith(OLD_JAVA) && !isOldJava()) {
                    continue;
                }
                known.put(line.replace(OLD_JAVA, "").trim(), !line.endsWith(OLD_JAVA));
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return known;
    }

    static Set<String> known(String name) {
        return read(name).keySet();
    }

    private static String path(String name) {
        return "guardrails/" + name + ".txt";
    }

    static void assertMatches(String name, Collection<String> actual) {
        Map<String, Boolean> known = read(name);
        Set<String> added = new TreeSet<>(actual);
        added.removeAll(known.keySet());
        Set<String> fixed = new TreeSet<>();
        known.forEach((line, always) -> {
            if (always) {
                fixed.add(line);
            }
        });
        fixed.removeAll(actual);

        StringBuilder message = new StringBuilder();
        if (!added.isEmpty()) {
            message.append("New problems. Fix them. Only if one is intended, add its line to src/test/resources/")
                .append(path(name)).append(":\n");
            added.forEach(line -> message.append(line).append('\n'));
        }
        if (!fixed.isEmpty()) {
            message.append("No longer a problem. Remove these lines from src/test/resources/").append(path(name)).append(":\n");
            fixed.forEach(line -> message.append(line).append('\n'));
        }
        if (message.length() > 0) {
            fail(message.toString());
        }
    }
}
