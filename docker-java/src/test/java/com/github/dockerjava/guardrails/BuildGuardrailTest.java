package com.github.dockerjava.guardrails;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;

/**
 * Checks what our users get to see of the build.
 */
public class BuildGuardrailTest {

    /**
     * A BOM only has an effect on its users through {@code dependencyManagement}.
     */
    @Test
    public void bomManagesEveryPublishedModule() throws Exception {
        Document root = parse(new File("../pom.xml"));
        Set<String> published = new TreeSet<>();
        for (String module : text(root, "module")) {
            Element project = parse(new File("../" + module + "/pom.xml")).getDocumentElement();
            if (!"pom".equals(child(project, "packaging"))) {
                published.add(child(project, "artifactId"));
            }
        }
        for (String excluded : text(root, "excludeArtifacts")) {
            published.removeAll(Arrays.asList(excluded.split("\\s*,\\s*")));
        }

        Document bom = parse(new File("../docker-java-bom/pom.xml"));
        Set<String> managed = new TreeSet<>();
        for (Element dependency : elements(bom, "dependency")) {
            assertEquals("dependencyManagement", dependency.getParentNode().getParentNode().getNodeName());
            managed.add(child(dependency, "artifactId"));
        }
        assertEquals(published, managed);
    }

    @Test
    public void everyTransportIsChecked() throws Exception {
        Set<String> transports = new TreeSet<>();
        for (String module : text(parse(new File("../pom.xml")), "module")) {
            if (module.startsWith("docker-java-transport-")) {
                transports.add(module.substring("docker-java-transport-".length()));
            }
        }
        // No transport of its own, and checked by PackagingGuardrailIT because it only exists as a JAR.
        transports.removeAll(Arrays.asList("tck", "zerodep"));
        assertEquals("Add new transports to TransportGuardrailTest", transports, new TreeSet<>(TransportGuardrailTest.TRANSPORTS.keySet()));
    }

    private static Document parse(File file) throws Exception {
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file);
    }

    private static List<Element> elements(Document document, String name) {
        return IntStream.range(0, document.getElementsByTagName(name).getLength())
            .mapToObj(i -> (Element) document.getElementsByTagName(name).item(i))
            .collect(Collectors.toList());
    }

    private static List<String> text(Document document, String name) {
        return elements(document, name).stream().map(it -> it.getTextContent().trim()).collect(Collectors.toList());
    }

    private static String child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeName().equals(name)) {
                return node.getTextContent().trim();
            }
        }
        return null;
    }
}
