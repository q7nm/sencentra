package io.github.q7nm.sencentra.gui.widgets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

@Tag("component")
final class SencentraIconsTest {

    @Test
    void everyKindHasOnePrivateStandaloneSvg() throws Exception {
        Path resources = Path.of("src/main/resources");
        var factory = DocumentBuilderFactory.newDefaultNSInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var parser = factory.newDocumentBuilder();
        var manifest = parser.parse(resources.resolve("sencentra-icons.gresource.xml").toFile());
        var bundles = manifest.getElementsByTagName("gresource");
        assertEquals(1, bundles.getLength());
        var bundle = (Element) Objects.requireNonNull(bundles.item(0));
        String prefix = bundle.getAttribute("prefix") + "/";
        assertEquals("/io/github/q7nm/sencentra/", prefix);
        var files = bundle.getElementsByTagName("file");
        var registered = new HashSet<String>();
        for (int i = 0; i < files.getLength(); i++) {
            var entry = (Element) Objects.requireNonNull(files.item(i));
            assertTrue(!entry.hasAttributes());
            assertTrue(registered.add(entry.getTextContent()), "Duplicate resource entry");
        }

        var paths = new HashSet<String>();
        var names = new HashSet<String>();
        for (var kind : SencentraIcons.Kind.values()) {
            String path = kind.resourcePath();
            assertTrue(path.startsWith(prefix), path);
            String relative = path.substring(prefix.length());
            assertTrue(paths.add(relative), path);
            String name = relative.substring(relative.lastIndexOf('/') + 1);
            assertTrue(name.matches("sencentra-[a-z]+(?:-[a-z]+)*\\.svg") && names.add(name), path);
            var svg = parser.parse(resources.resolve(relative).toFile()).getDocumentElement();
            assertEquals("svg", svg.getLocalName(), path);
            assertEquals("http://www.w3.org/2000/svg", svg.getNamespaceURI(), path);
            assertEquals("0 0 24 24", svg.getAttribute("viewBox"), path);
            assertEquals("24", svg.getAttribute("width"), path);
            assertEquals("24", svg.getAttribute("height"), path);
            assertTrue(svg.hasChildNodes(), path);
            var children = svg.getElementsByTagName("*");
            for (int i = 0; i < children.getLength(); i++) {
                var node = (Element) Objects.requireNonNull(children.item(i));
                assertTrue(Set.of("g", "path", "ellipse", "rect").contains(node.getLocalName()), path);
                assertTrue(!node.hasAttribute("href") && !node.hasAttribute("xlink:href"), path);
            }
        }
        assertEquals(paths, registered);
        try (var filesOnDisk = Files.walk(resources.resolve("icons"))) {
            var svgPaths = new HashSet<String>();
            filesOnDisk.filter(Files::isRegularFile)
                    .forEach(file -> svgPaths.add(resources.relativize(file).toString().replace('\\', '/')));
            assertEquals(paths, svgPaths);
        }
        try (var compiled = Objects.requireNonNull(
                SencentraIcons.class.getResourceAsStream("/sencentra-icons.gresource"),
                "The icon bundle must be present in Java build output")) {
            assertTrue(compiled.read() != -1, "The icon bundle must contain data");
        }
    }
}
