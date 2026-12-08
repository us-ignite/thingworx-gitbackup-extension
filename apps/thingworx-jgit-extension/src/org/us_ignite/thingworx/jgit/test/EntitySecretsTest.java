package org.us_ignite.thingworx.jgit.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

class EntitySecretsTest {
    /** Only the property named {@code inherited} is a PASSWORD by its definition. */
    private static final EntitySecrets.Definitions DEFINITIONS =
            (tag, entity, property) -> "inherited".equals(property);

    private static final String SHAPE =
            "<DataShape><FieldDefinitions><FieldDefinition baseType=\"STRING\" name=\"url\"/>"
                    + "<FieldDefinition baseType=\"PASSWORD\" name=\"pw\"/>"
                    + "</FieldDefinitions></DataShape>";

    private static String table(String name, boolean multiRow, String url, String password) {
        return "<ConfigurationTable isMultiRow=\""
                + multiRow
                + "\" name=\""
                + name
                + "\">"
                + SHAPE
                + "<Rows><Row><pw>"
                + password
                + "</pw><url>"
                + url
                + "</url></Row></Rows></ConfigurationTable>";
    }

    private static String entity(String tables, String rest) {
        return "<MediaEntity name=\"M\"><ConfigurationTables>"
                + tables
                + "</ConfigurationTables>"
                + rest
                + "</MediaEntity>";
    }

    private static String document(String header, String entity) {
        return "<Entities " + header + "><MediaEntities>" + entity + "</MediaEntities></Entities>";
    }

    private static String prepare(String git, String live) throws Exception {
        return EntitySecrets.prepareImport(git, DEFINITIONS, (collection, name) -> live);
    }

    @Test
    void singleRowTableTakesSettingsFromGitAndThePasswordFromTheServer() throws Exception {
        String git =
                document("universal=\"password\"", entity(table("C", false, "new", "git"), ""));
        String staged = prepare(git, entity(table("C", false, "old", "live"), ""));
        assertTrue(staged.contains("<url>new</url>"), staged);
        assertTrue(staged.contains("<pw>live</pw>"), staged);
        assertFalse(staged.contains("git"), staged);
    }

    @Test
    void multiRowTableStaysOnTheServer() throws Exception {
        String git =
                document("universal=\"password\"", entity(table("C", true, "git", ""), "<x/>"));
        String staged = prepare(git, entity(table("C", true, "old", "live"), ""));
        assertTrue(staged.contains("<url>old</url>"), staged);
        assertFalse(staged.contains("git"), staged);
        assertFalse(prepare(git, null).contains("<ConfigurationTable "), "A new entity has none");
    }

    /** ThingWorx 10.2 exports no version, and without one it discards encrypted values. */
    @Test
    void restoredSecretsAreMarkedAsEncryptedByThisServer() throws Exception {
        String live = entity(table("C", false, "old", "live"), "");
        String git = entity(table("C", false, "new", ""), "");
        Document noVersion =
                EntitySecrets.parse(
                        prepare(document("universal=\"password;sourceControl\"", git), live));
        assertEquals("", noVersion.getDocumentElement().getAttribute("universal"));
        assertTrue(
                noVersion.getDocumentElement().getAttribute("majorVersion").matches("\\d+"),
                "a version is required");
        Document version =
                EntitySecrets.parse(
                        prepare(document("majorVersion=\"10\" minorVersion=\"1\"", git), live));
        assertEquals("1", version.getDocumentElement().getAttribute("minorVersion"));
    }

    @Test
    void entitiesWithoutSecretsAreUnchanged() throws Exception {
        String shape = SHAPE.replace("PASSWORD", "STRING");
        String git =
                document(
                        "universal=\"password\"",
                        entity(table("C", true, "a", "b").replace(SHAPE, shape), ""));
        String live = entity(table("C", true, "x", "y").replace(SHAPE, shape), "");
        assertSame(git, prepare(git, live));
    }

    @Test
    void secretPropertyValuesAreRemovedHoweverTheyAreDefined() throws Exception {
        Document thing =
                EntitySecrets.parse(
                        "<Entities><Things><Thing name=\"T\"><ThingProperties>"
                                + "<plain><Value>kept</Value></plain><own><Value/></own>"
                                + "<inherited><Value/></inherited><table><Value><infoTable>"
                                + SHAPE
                                + "</infoTable></Value></table></ThingProperties><ThingShape>"
                                + "<PropertyDefinitions><PropertyDefinition baseType=\"PASSWORD\""
                                + " name=\"own\"/></PropertyDefinitions></ThingShape>"
                                + "</Thing></Things></Entities>");
        var entity = EntitySecrets.entities(thing).get(0);
        assertTrue(EntitySecrets.remove(entity, DEFINITIONS));
        var left = EntitySecrets.children(EntitySecrets.child(entity, "ThingProperties"), null);
        assertEquals(1, left.size());
        assertEquals("plain", left.get(0).getTagName());
        assertFalse(EntitySecrets.remove(entity, DEFINITIONS), "nothing is left to remove");
    }

    /** The caller then leaves the entity out: importing it would erase its secrets. */
    @Test
    void unreadableLiveEntityIsAnError() {
        assertThrows(
                IllegalStateException.class,
                () ->
                        EntitySecrets.prepareImport(
                                document("", entity("", "")),
                                DEFINITIONS,
                                (collection, name) -> {
                                    throw new IllegalStateException("unreadable");
                                }));
    }
}
