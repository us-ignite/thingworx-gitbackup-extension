package org.us_ignite.thingworx.jgit.extension;

import com.thingworx.common.utils.XMLUtilities;
import java.io.StringWriter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.w3c.dom.Document;
import org.w3c.dom.Node;

/**
 * Writes an entity document exactly as the ThingWorx exporter does, so a file the extension edits
 * after an export, such as a sanitized User, stays byte-for-byte in the platform's format and Git
 * shows only the real change.
 *
 * <p>The platform's formatter indents every element and pads each CDATA section with a newline and
 * the element's indentation, adding that indentation to every line inside it. Formatting a document
 * parsed from an export would add that padding a second time, so {@link #format} first removes it:
 * the whitespace-only text between elements and the padding inside each CDATA section. Parsing an
 * export and formatting it again returns the same text.
 */
final class PlatformXml {
    private static final Pattern CDATA_PADDING = Pattern.compile("^\\n( *)");

    private PlatformXml() {}

    /** The document as the ThingWorx exporter writes it. Removes the formatting it holds. */
    static String format(Document document) throws Exception {
        unformat(document);
        StringWriter out = new StringWriter();
        XMLUtilities.outputXMLDocFormatted(document, out);
        return out.toString();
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
