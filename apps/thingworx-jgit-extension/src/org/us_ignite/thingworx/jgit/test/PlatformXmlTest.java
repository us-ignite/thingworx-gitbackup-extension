package org.us_ignite.thingworx.jgit.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

class PlatformXmlTest {
    /** A User as the ThingWorx exporter writes it, with a multi-line CDATA value. */
    private static final String EXPORTED =
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <Entities
             majorVersion="10"
             minorVersion="2"
             universal="password">
                <Users>
                    <User
                     description=""
                     enabled="true"
                     locked="false"
                     lockedTime="1970-01-01T00:00:00.000Z"
                     name="alice"
                     passwordHash="h"
                     tags="">
                        <ConfigurationTables></ConfigurationTables>
                        <UserExtensions>
                            <Rows>
                                <Row>
                                    <code>
                                    <![CDATA[
                                    if (x) {
                                      y();
                                    }
                                    ]]>
                                    </code>
                                    <empty></empty>
                                </Row>
                            </Rows>
                        </UserExtensions>
                    </User>
                </Users>
            </Entities>
            """;

    private static Document parse(String xml) throws Exception {
        return SafeXml.newDocumentBuilder()
                .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void formattingAnExportReturnsItUnchanged() throws Exception {
        assertEquals(EXPORTED, PlatformXml.format(parse(EXPORTED)));
    }

    @Test
    void formattingIsStableAcrossRepeatedPasses() throws Exception {
        String once = PlatformXml.format(parse(EXPORTED));
        assertEquals(once, PlatformXml.format(parse(PlatformXml.format(parse(once)))));
    }

    @Test
    void compactDocumentIsWrittenInThePlatformFormat() throws Exception {
        String compact =
                "<Entities majorVersion=\"10\" minorVersion=\"2\" universal=\"password\"><Users>"
                        + "<User tags=\"\" name=\"alice\" passwordHash=\"h\" locked=\"false\""
                        + " lockedTime=\"1970-01-01T00:00:00.000Z\" enabled=\"true\""
                        + " description=\"\"><ConfigurationTables/><UserExtensions><Rows><Row>"
                        + "<code><![CDATA[if (x) {\n  y();\n}]]></code><empty/></Row></Rows>"
                        + "</UserExtensions></User></Users></Entities>";
        assertEquals(EXPORTED, PlatformXml.format(parse(compact)));
    }

    @Test
    void sanitizedUserOnlyLosesTheServerLocalLines() throws Exception {
        List<String> names = new ArrayList<>();
        Predicate<String> noPasswordProperties = property -> false;
        String sanitized = UserSync.sanitizeExport(EXPORTED, noPasswordProperties, names);
        String expected =
                EXPORTED.replace("         enabled=\"true\"\n", "")
                        .replace("         locked=\"false\"\n", "")
                        .replace("         lockedTime=\"1970-01-01T00:00:00.000Z\"\n", "")
                        .replace("         passwordHash=\"h\"\n", "");
        assertEquals(expected, sanitized);
        assertEquals(List.of("alice"), names);
    }

    @Test
    void cdataWithoutPlatformPaddingIsKept() {
        assertEquals("  leading", PlatformXml.unpad("  leading"));
        assertEquals("\n  no trailing indent", PlatformXml.unpad("\n  no trailing indent"));
        assertEquals("a\n  b", PlatformXml.unpad("\n    a\n      b\n    "));
    }
}
