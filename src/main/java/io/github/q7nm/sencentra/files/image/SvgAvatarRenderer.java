package io.github.q7nm.sencentra.files.image;

import io.github.q7nm.sencentra.config.ProfileLimits;
import org.apache.batik.bridge.ExternalResourceSecurity;
import org.apache.batik.bridge.NoLoadExternalResourceSecurity;
import org.apache.batik.bridge.NoLoadScriptSecurity;
import org.apache.batik.bridge.ScriptSecurity;
import org.apache.batik.bridge.UserAgent;
import org.apache.batik.transcoder.TranscoderInput;
import org.apache.batik.transcoder.TranscoderOutput;
import org.apache.batik.transcoder.image.ImageTranscoder;
import org.apache.batik.util.ParsedURL;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Local-only SVG import; never used to decode received profile data. */
final class SvgAvatarRenderer {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final String SVG = "http://www.w3.org/2000/svg";
    private static final Set<String> ELEMENTS = Set.of("svg", "g", "defs", "title", "desc", "metadata",
            "path", "rect", "circle", "ellipse", "line", "polyline", "polygon", "linearGradient",
            "radialGradient", "stop", "clipPath", "text", "tspan", "style");
    private static final Pattern LOCAL_URL = Pattern.compile("url\\(\\s*['\"]?#[A-Za-z0-9_.:-]+['\"]?\\s*\\)",
            Pattern.CASE_INSENSITIVE);

    private SvgAvatarRenderer() {
    }

    static BufferedImage render(byte[] input) throws IOException {
        if (input.length > MAX_BYTES)
            throw new IOException("SVG source must be at most 2 MiB.");
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler() {
                @Override
                public void error(SAXParseException error) throws SAXException {
                    throw error;
                }

                @Override
                public void fatalError(SAXParseException error) throws SAXException {
                    throw error;
                }
            });
            Document doc = builder.parse(new ByteArrayInputStream(input));
            Element root = doc.getDocumentElement();
            if (root == null || !SVG.equals(root.getNamespaceURI()) || !"svg".equals(root.getLocalName()))
                throw new IOException("Choose a PNG, JPEG or static SVG image.");
            stripMetadata(root, 0);
            validate(doc, 0, new int[] { 0 });
            Rasterizer rasterizer = new Rasterizer();
            rasterizer.addTranscodingHint(ImageTranscoder.KEY_WIDTH, (float) ProfileLimits.MAX_AVATAR_EDGE);
            rasterizer.addTranscodingHint(ImageTranscoder.KEY_HEIGHT, (float) ProfileLimits.MAX_AVATAR_EDGE);
            rasterizer.addTranscodingHint(ImageTranscoder.KEY_EXECUTE_ONLOAD, false);
            rasterizer.transcode(new TranscoderInput(doc), new TranscoderOutput());
            if (rasterizer.image == null)
                throw new IOException("Could not render SVG.");
            return rasterizer.image;
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("Could not read PNG, JPEG or static SVG image.", error);
        }
    }

    private static void stripMetadata(Element element, int depth) throws IOException {
        if (depth > 64)
            throw new IOException("SVG is too complex.");
        for (Node child = element.getFirstChild(); child != null;) {
            Node next = child.getNextSibling();
            if (child instanceof Element nested) {
                String ns = nested.getNamespaceURI();
                String name = nested.getLocalName();
                if (SVG.equals(ns) && "metadata".equals(name)
                        || "http://sodipodi.sourceforge.net/DTD/sodipodi-0.dtd".equals(ns) && "namedview".equals(name))
                    element.removeChild(child);
                else
                    stripMetadata(nested, depth + 1);
            }
            child = next;
        }
    }

    private static void validate(Node node, int depth, int[] count) throws IOException {
        if (depth > 64 || ++count[0] > 10000)
            throw new IOException("SVG is too complex.");
        if (node.getNodeType() == Node.PROCESSING_INSTRUCTION_NODE || node.getNodeType() == Node.DOCUMENT_TYPE_NODE)
            throw new IOException("SVG external instructions are not supported.");
        if (node instanceof Element element) {
            String name = element.getLocalName();
            if (!SVG.equals(element.getNamespaceURI()) || !ELEMENTS.contains(name))
                throw new IOException("SVG contains unsupported elements: " + name);
            if ("style".equals(name))
                validateCss(element.getTextContent());
            var attrs = element.getAttributes();
            for (int i = 0; i < attrs.getLength(); i++) {
                Node attr = attrs.item(i);
                if (XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(attr.getNamespaceURI()))
                    continue;
                if ("http://www.inkscape.org/namespaces/inkscape".equals(attr.getNamespaceURI())
                        || "http://sodipodi.sourceforge.net/DTD/sodipodi-0.dtd".equals(attr.getNamespaceURI()))
                    continue;
                String key = attr.getLocalName() == null ? attr.getNodeName() : attr.getLocalName();
                String value = attr.getNodeValue();
                if (key.toLowerCase(Locale.ROOT).startsWith("on") || "base".equals(key))
                    throw new IOException("Active SVG content is not supported.");
                if ("href".equals(key) && !value.matches("#[A-Za-z0-9_.:-]+"))
                    throw new IOException("External SVG references are not supported.");
                validateCss(value);
            }
        }
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling())
            validate(child, depth + 1, count);
    }

    private static void validateCss(String value) throws IOException {
        String clean = LOCAL_URL.matcher(value).replaceAll("").toLowerCase(Locale.ROOT);
        if (clean.contains("url") || clean.contains("@") || clean.indexOf(92) >= 0 || clean.contains("/*"))
            throw new IOException("SVG contains unsupported resource references.");
    }

    private static final class Rasterizer extends ImageTranscoder {
        private BufferedImage image;

        @Override
        protected UserAgent createUserAgent() {
            return new SVGAbstractTranscoderUserAgent() {
                @Override
                public ExternalResourceSecurity getExternalResourceSecurity(ParsedURL resource, ParsedURL document) {
                    return new NoLoadExternalResourceSecurity();
                }

                @Override
                public ScriptSecurity getScriptSecurity(String type, ParsedURL script, ParsedURL document) {
                    return new NoLoadScriptSecurity(type);
                }
            };
        }

        @Override
        public BufferedImage createImage(int width, int height) {
            if (width < 1 || height < 1 || width > ProfileLimits.MAX_AVATAR_EDGE
                    || height > ProfileLimits.MAX_AVATAR_EDGE)
                throw new IllegalArgumentException("Invalid SVG output size");
            return new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        }

        @Override
        public void writeImage(BufferedImage value, TranscoderOutput output) {
            image = value;
        }
    }
}
