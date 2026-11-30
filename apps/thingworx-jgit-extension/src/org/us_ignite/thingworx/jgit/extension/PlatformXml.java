package org.us_ignite.thingworx.jgit.extension;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

/**
 * Writes an entity document exactly as the ThingWorx exporter does, so a file the extension edits
 * after an export, such as a sanitized User, stays byte-for-byte in the platform's format and Git
 * shows only the real change.
 *
 * <p>The platform's format:
 *
 * <ul>
 *   <li>the declaration {@code <?xml version="1.0" encoding="UTF-8"?>} on its own line;
 *   <li>four spaces of indentation per level;
 *   <li>attributes in name order, each on its own line, indented one space past its element;
 *   <li>an element without content written as {@code <X></X>}, and one holding only text on one
 *       line;
 *   <li>a CDATA section on its own lines at its element's indentation, with that indentation added
 *       to every line inside it, blank lines included;
 *   <li>{@code &}, {@code <}, {@code >} and {@code "} escaped in attributes, and line breaks as
 *       {@code &#xA;}.
 * </ul>
 *
 * <p>A document parsed from an export holds that formatting as content, so {@link #format} first
 * removes it: the whitespace-only text between elements and the padding inside each CDATA section.
 * Parsing an export and formatting it again returns the same text. The platform's own formatter
 * ({@code XMLUtilities}) is not used: the Extension SDK only stubs it.
 */
final class PlatformXml {
    private static final Pattern CDATA_PADDING = Pattern.compile("^\\n( *)");
    private static final String INDENT = "    ";

    private PlatformXml() {}

    /** The document as the ThingWorx exporter writes it. Removes the formatting it holds. */
    static String format(Document document) {
        unformat(document);
        StringBuilder out = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        writeElement(out, document.getDocumentElement(), "");
        return out.append('\n').toString();
    }

    private static void writeElement(StringBuilder out, Element element, String indent) {
        out.append(indent).append('<').append(element.getTagName());
        for (Attr attribute : sortedAttributes(element)) {
            out.append('\n').append(indent).append(' ').append(attribute.getName()).append("=\"");
            escape(out, attribute.getValue(), true);
            out.append('"');
        }
        out.append('>');
        if (holdsOnlyText(element)) {
            for (Node c = element.getFirstChild(); c != null; c = c.getNextSibling()) {
                escape(out, c.getNodeValue(), false);
            }
        } else {
            String childIndent = indent + INDENT;
            for (Node c = element.getFirstChild(); c != null; c = c.getNextSibling()) {
                out.append('\n');
                switch (c.getNodeType()) {
                    case Node.ELEMENT_NODE -> writeElement(out, (Element) c, childIndent);
                    case Node.CDATA_SECTION_NODE -> writeCdata(out, c.getNodeValue(), indent);
                    case Node.COMMENT_NODE ->
                            out.append(indent)
                                    .append("<!--")
                                    .append(c.getNodeValue())
                                    .append("-->");
                    default -> {
                        out.append(indent);
                        escape(out, c.getNodeValue(), false);
                    }
                }
            }
            out.append('\n').append(indent);
        }
        out.append("</").append(element.getTagName()).append('>');
    }

    /** Whether the element is empty or holds only text, so it is written on one line. */
    private static boolean holdsOnlyText(Element element) {
        for (Node c = element.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (c.getNodeType() != Node.TEXT_NODE) return false;
        }
        return true;
    }

    private static void writeCdata(StringBuilder out, String text, String indent) {
        out.append(indent).append("<![CDATA[");
        for (String line : text.split("\n", -1)) out.append('\n').append(indent).append(line);
        out.append('\n').append(indent).append("]]>");
    }

    private static List<Attr> sortedAttributes(Element element) {
        NamedNodeMap map = element.getAttributes();
        List<Attr> attributes = new ArrayList<>(map.getLength());
        for (int i = 0; i < map.getLength(); i++) attributes.add((Attr) map.item(i));
        attributes.sort(Comparator.comparing(Attr::getName));
        return attributes;
    }

    private static void escape(StringBuilder out, String text, boolean attribute) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append(attribute ? "&quot;" : "\"");
                case '\n' -> out.append(attribute ? "&#xA;" : "\n");
                case '\r' -> out.append("&#xD;");
                case '\t' -> out.append(attribute ? "&#x9;" : "\t");
                default -> out.append(c);
            }
        }
    }

    /** Removes the indentation the platform's formatter adds, leaving the content alone. */
    static void unformat(Node parent) {
        for (Node child = parent.getFirstChild(); child != null; ) {
            Node next = child.getNextSibling();
            switch (child.getNodeType()) {
                case Node.TEXT_NODE -> {
                    if (isIndentation(child.getNodeValue())) parent.removeChild(child);
                }
                case Node.CDATA_SECTION_NODE -> child.setNodeValue(unpad(child.getNodeValue()));
                case Node.ELEMENT_NODE -> unformat(child);
                default -> {}
            }
            child = next;
        }
    }

    /** Whitespace that spans lines, which only the formatter writes between elements. */
    private static boolean isIndentation(String text) {
        return text.isBlank() && text.indexOf('\n') >= 0;
    }

    /**
     * Removes the padding the formatter adds to a CDATA section: a leading newline and indentation,
     * the same indentation at the start of every later line, and a trailing newline and
     * indentation. Text without that padding is returned unchanged.
     */
    static String unpad(String text) {
        Matcher leading = CDATA_PADDING.matcher(text);
        if (!leading.find()) return text;
        String indent = leading.group(1);
        String trailing = "\n" + indent;
        if (text.length() < leading.end() + trailing.length() || !text.endsWith(trailing)) {
            return text;
        }
        String body = text.substring(leading.end(), text.length() - trailing.length());
        StringBuilder result = new StringBuilder(body.length());
        String[] lines = body.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (i > 0) {
                result.append('\n');
                if (line.startsWith(indent)) line = line.substring(indent.length());
            }
            result.append(line);
        }
        return result.toString();
    }
}
