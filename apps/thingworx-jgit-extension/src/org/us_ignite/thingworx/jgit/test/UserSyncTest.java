package org.us_ignite.thingworx.jgit.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

class UserSyncTest {
    @TempDir Path directory;

    /** GitPassphrase stands in for a scalar PASSWORD extension property. */
    private static final EntitySecrets.Definitions SECRET_PROPERTIES =
            (tag, entity, property) -> "GitPassphrase".equals(property);

    private static final String KEYS_SHAPE =
            "<DataShape><FieldDefinitions>"
                    + "<FieldDefinition aspect.isPrimaryKey=\"true\" baseType=\"STRING\" name=\"SshKeyFingerprint\" ordinal=\"1\"/>"
                    + "<FieldDefinition baseType=\"PASSWORD\" name=\"SshPrivateKey\" ordinal=\"2\"/>"
                    + "<FieldDefinition baseType=\"STRING\" name=\"SshKeyLabel\" ordinal=\"3\"/>"
                    + "</FieldDefinitions></DataShape>";

    private static String keyRow(String fingerprint, String privateKey, String label) {
        return "<Row><SshKeyFingerprint><![CDATA["
                + fingerprint
                + "]]></SshKeyFingerprint>"
                + (privateKey.isEmpty()
                        ? "<SshPrivateKey/>"
                        : "<SshPrivateKey><![CDATA[" + privateKey + "]]></SshPrivateKey>")
                + "<SshKeyLabel><![CDATA["
                + label
                + "]]></SshKeyLabel></Row>";
    }

    private static String extension(String name, String value) {
        return "<Row><lastUpdateTime>1970-01-01T00:00:00.000Z</lastUpdateTime><name><![CDATA["
                + name
                + "]]></name>"
                + (value.isEmpty() ? "<value/>" : "<value>" + value + "</value>")
                + "</Row>";
    }

    private static String extensions(String... rows) {
        return "<ConfigurationTables><ConfigurationTable name=\"UserExtensions\" isMultiRow=\"true\">"
                + "<DataShape><FieldDefinitions>"
                + "<FieldDefinition aspect.isPrimaryKey=\"true\" baseType=\"STRING\" name=\"name\"/>"
                + "<FieldDefinition baseType=\"STRING\" name=\"value\"/>"
                + "</FieldDefinitions></DataShape><Rows>"
                + String.join("", rows)
                + "</Rows></ConfigurationTable></ConfigurationTables>";
    }

    /** As versions before 6.20.3 exported it: key table included, PASSWORD values blank. */
    private static final String GIT_USER =
            "<Entities majorVersion=\"10\" minorVersion=\"2\" universal=\"password\"><Users>"
                    + "<User name=\"alice\" description=\"from git\" enabled=\"true\" locked=\"false\""
                    + " lockedTime=\"1970-01-01T00:00:00.000Z\" projectName=\"Example\">"
                    + extensions(
                            extension("firstName", "<![CDATA[Alice]]>"),
                            extension("GitPassphrase", ""),
                            extension(
                                    "UserSshKeys",
                                    "<infoTable>"
                                            + KEYS_SHAPE
                                            + "<Rows>"
                                            + keyRow("SHA256:shared", "", "renamed in git")
                                            + keyRow("SHA256:gitonly", "", "git only")
                                            + "</Rows></infoTable>"))
                    + "</User></Users></Entities>";

    /** As the platform serializes the live user: hash, state and encrypted values included. */
    private static final String LIVE_USER =
            "<User name=\"alice\" description=\"live\" enabled=\"false\" locked=\"true\""
                    + " lockedTime=\"2026-11-01T00:00:00.000Z\" passwordHash=\"100000:abc:def\""
                    + " passwordHashAlgorithm=\"PBKDF2WithHmacSHA512\" passwordHashIterationCount=\"100000\""
                    + " passwordHashSaltSizeInBytes=\"64\" passwordHashSizeInBytes=\"64\" projectName=\"Example\">"
                    + extensions(
                            extension("firstName", "<![CDATA[Live]]>"),
                            extension("GitPassphrase", "<![CDATA[c2FsdA==:cGFzcw==]]>"),
                            extension("liveOnly", "<![CDATA[kept]]>"),
                            extension(
                                    "UserSshKeys",
                                    "<infoTable>"
                                            + KEYS_SHAPE
                                            + "<Rows>"
                                            + keyRow(
                                                    "SHA256:shared",
                                                    "c2FsdA==:a2V5MQ==",
                                                    "live label")
                                            + keyRow(
                                                    "SHA256:liveonly",
                                                    "c2FsdA==:a2V5Mg==",
                                                    "live only")
                                            + "</Rows></infoTable>"))
                    + "</User>";

    private static Document parse(String xml) throws Exception {
        return SafeXml.newDocumentBuilder()
                .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static String text(Document document, String xpath) throws Exception {
        // The platform's format pads CDATA with indentation, which ThingWorx trims on import.
        return XPathFactory.newInstance()
                .newXPath()
                .evaluate("normalize-space(" + xpath + ")", document);
    }

    private static int count(Document document, String xpath) throws Exception {
        return ((NodeList)
                        XPathFactory.newInstance()
                                .newXPath()
                                .evaluate(xpath, document, XPathConstants.NODESET))
                .getLength();
    }

    private static Element user(Document document) {
        return (Element) document.getElementsByTagName("User").item(0);
    }

    private static String extensionValue(String name) {
        return "//ConfigurationTable[@name='UserExtensions']/Rows/Row[normalize-space(name)='"
                + name
                + "']/value";
    }

    private static String key(String fingerprint, String field) {
        return extensionValue("UserSshKeys")
                + "/infoTable/Rows/Row[normalize-space(SshKeyFingerprint)='"
                + fingerprint
                + "']/"
                + field;
    }

    @Test
    void existingUserKeepsHashStateAndSecretsAndTakesTheRestFromGit() throws Exception {
        UserSync.GitUser git = UserSync.split(GIT_USER).get(0);
        Document staged =
                parse(
                        UserSync.prepareImport(
                                git,
                                new UserSync.LiveUser(LIVE_USER),
                                SECRET_PROPERTIES,
                                "unused"));
        Element alice = user(staged);

        assertEquals("", staged.getDocumentElement().getAttribute("universal"));
        assertEquals("from git", alice.getAttribute("description"));
        assertEquals("100000:abc:def", alice.getAttribute("passwordHash"));
        assertEquals("100000", alice.getAttribute("passwordHashIterationCount"));
        assertEquals("false", alice.getAttribute("enabled"));
        assertEquals("true", alice.getAttribute("locked"));
        assertEquals("2026-11-01T00:00:00.000Z", alice.getAttribute("lockedTime"));
        assertFalse(alice.hasAttribute("plainTextPassword"));

        assertEquals("Alice", text(staged, extensionValue("firstName")));
        assertEquals("c2FsdA==:cGFzcw==", text(staged, extensionValue("GitPassphrase")));
        assertEquals("kept", text(staged, extensionValue("liveOnly")));

        assertEquals("c2FsdA==:a2V5MQ==", text(staged, key("SHA256:shared", "SshPrivateKey")));
        assertEquals("live label", text(staged, key("SHA256:shared", "SshKeyLabel")));
        assertEquals("c2FsdA==:a2V5Mg==", text(staged, key("SHA256:liveonly", "SshPrivateKey")));
        assertEquals(2, count(staged, extensionValue("UserSshKeys") + "/infoTable/Rows/Row"));
        assertEquals(1, count(staged, extensionValue("UserSshKeys")));
        assertEquals(1, count(staged, extensionValue("GitPassphrase")));
    }

    @Test
    void newUserIsCreatedDisabledWithTheGivenPasswordAndNoSecrets() throws Exception {
        UserSync.GitUser git = UserSync.split(GIT_USER).get(0);
        Document staged =
                parse(UserSync.prepareImport(git, null, SECRET_PROPERTIES, "Rand0m!Passw0rd"));
        Element alice = user(staged);

        assertEquals("Rand0m!Passw0rd", alice.getAttribute("plainTextPassword"));
        assertEquals("false", alice.getAttribute("enabled"));
        assertEquals("false", alice.getAttribute("locked"));
        assertFalse(alice.hasAttribute("passwordHash"));
        assertFalse(alice.hasAttribute("lockedTime"));
        assertEquals("Alice", text(staged, extensionValue("firstName")));
        assertEquals(0, count(staged, extensionValue("UserSshKeys")));
        assertEquals(0, count(staged, extensionValue("GitPassphrase")));
    }

    @Test
    void secretsWrittenIntoGitByHandAreNeverImported() throws Exception {
        String edited =
                GIT_USER.replace(
                                extension("GitPassphrase", ""),
                                extension("GitPassphrase", "<![CDATA[plain text]]>"))
                        .replace(
                                keyRow("SHA256:gitonly", "", "git only"),
                                keyRow("SHA256:gitonly", "-----BEGIN KEY-----", "git only"));
        Document staged =
                parse(
                        UserSync.prepareImport(
                                UserSync.split(edited).get(0), null, SECRET_PROPERTIES, "x"));
        assertEquals(0, count(staged, extensionValue("GitPassphrase")));
        assertEquals(0, count(staged, extensionValue("UserSshKeys")));
    }

    /**
     * Versions before 6.20.3 matched key rows on their raw text. Git files pad values with
     * whitespace, so no row matched and every sync added blank copies of each key.
     */
    @Test
    void repeatedSyncsNeverAddOrLoseKeys() throws Exception {
        String live = LIVE_USER;
        for (int i = 0; i < 3; i++) {
            String git =
                    UserSync.sanitizeExport(
                            "<Entities><Users>" + live + "</Users></Entities>",
                            SECRET_PROPERTIES,
                            null);
            Document staged =
                    parse(
                            UserSync.prepareImport(
                                    UserSync.split(git).get(0),
                                    new UserSync.LiveUser(live),
                                    SECRET_PROPERTIES,
                                    "x"));
            assertEquals(2, count(staged, extensionValue("UserSshKeys") + "/infoTable/Rows/Row"));
            assertEquals("c2FsdA==:a2V5MQ==", text(staged, key("SHA256:shared", "SshPrivateKey")));
            assertEquals(
                    "c2FsdA==:a2V5Mg==", text(staged, key("SHA256:liveonly", "SshPrivateKey")));
            live = storedByThePlatform(staged);
        }
    }

    /** The User element with its values trimmed, as ThingWorx stores an import. */
    private static String storedByThePlatform(Document staged) throws Exception {
        NodeList values =
                (NodeList)
                        XPathFactory.newInstance()
                                .newXPath()
                                .evaluate("//Row//*[not(*)]", staged, XPathConstants.NODESET);
        for (int i = 0; i < values.getLength(); i++) {
            values.item(i).setTextContent(values.item(i).getTextContent().trim());
        }
        StringWriter xml = new StringWriter();
        Transformer transformer = TransformerFactory.newInstance().newTransformer();
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
        transformer.transform(new DOMSource(user(staged)), new StreamResult(xml));
        return xml.toString();
    }

    /** A table created from an empty default has no fields; only its definition tells. */
    @Test
    void secretTableStoredWithoutItsFieldsIsRecognisedByItsDefinition() throws Exception {
        EntitySecrets.Definitions defined =
                (tag, entity, property) -> "UserSshKeys".equals(property);
        String git = GIT_USER.replace(KEYS_SHAPE, "<DataShape><FieldDefinitions/></DataShape>");
        Document exported = parse(UserSync.sanitizeExport(git, defined, null));
        assertEquals(0, count(exported, extensionValue("UserSshKeys")));

        Document staged =
                parse(
                        UserSync.prepareImport(
                                UserSync.split(git).get(0),
                                new UserSync.LiveUser(LIVE_USER),
                                defined,
                                "x"));
        assertEquals(1, count(staged, extensionValue("UserSshKeys")));
        assertEquals("c2FsdA==:a2V5MQ==", text(staged, key("SHA256:shared", "SshPrivateKey")));
        assertEquals(0, count(staged, key("SHA256:gitonly", "SshKeyLabel")));
    }

    /** The live value's fields decide when neither the definition nor the Git copy does. */
    @Test
    void liveSecretTableReplacesAnUnrecognisedGitCopy() throws Exception {
        String git = GIT_USER.replace(KEYS_SHAPE, "<DataShape><FieldDefinitions/></DataShape>");
        Document staged =
                parse(
                        UserSync.prepareImport(
                                UserSync.split(git).get(0),
                                new UserSync.LiveUser(LIVE_USER),
                                (tag, entity, property) -> false,
                                "x"));
        assertEquals(1, count(staged, extensionValue("UserSshKeys")));
        assertEquals("c2FsdA==:a2V5MQ==", text(staged, key("SHA256:shared", "SshPrivateKey")));
        assertEquals(0, count(staged, key("SHA256:gitonly", "SshKeyLabel")));
    }

    @Test
    void tableWithoutSecretsStillTravels() throws Exception {
        String shape = KEYS_SHAPE.replace("PASSWORD", "STRING");
        String git = GIT_USER.replace(KEYS_SHAPE, shape);
        String live = LIVE_USER.replace(KEYS_SHAPE, shape);
        Document exported = parse(UserSync.sanitizeExport(git, SECRET_PROPERTIES, null));
        assertEquals("git only", text(exported, key("SHA256:gitonly", "SshKeyLabel")));

        Document staged =
                parse(
                        UserSync.prepareImport(
                                UserSync.split(git).get(0),
                                new UserSync.LiveUser(live),
                                SECRET_PROPERTIES,
                                "x"));
        assertEquals("renamed in git", text(staged, key("SHA256:shared", "SshKeyLabel")));
        assertEquals(0, count(staged, key("SHA256:liveonly", "SshKeyLabel")));
    }

    @Test
    void exportRemovesHashStateAndSecretExtensions() throws Exception {
        String exported =
                "<Entities universal=\"\"><Users>"
                        + LIVE_USER
                        + "</Users><Things><Thing name=\"T\"/></Things></Entities>";
        List<String> names = new ArrayList<>();
        Document sanitized = parse(UserSync.sanitizeExport(exported, SECRET_PROPERTIES, names));
        Element alice = user(sanitized);

        assertEquals(List.of("alice"), names);
        for (String attribute : UserSync.PASSWORD_ATTRIBUTES) {
            assertFalse(alice.hasAttribute(attribute), attribute);
        }
        for (String attribute : UserSync.STATE_ATTRIBUTES) {
            assertFalse(alice.hasAttribute(attribute), attribute);
        }
        assertEquals("live", alice.getAttribute("description"));
        assertEquals("Live", text(sanitized, extensionValue("firstName")));
        assertEquals("kept", text(sanitized, extensionValue("liveOnly")));
        assertEquals(0, count(sanitized, extensionValue("GitPassphrase")));
        assertEquals(0, count(sanitized, extensionValue("UserSshKeys")));
        assertEquals(1, count(sanitized, "//Things/Thing"));
    }

    @Test
    void exportInPlaceLeavesFilesWithoutUsersUntouched() throws Exception {
        Path snapshot = directory.resolve("snapshot");
        Path thing = snapshot.resolve("Things/T.xml");
        Path alice = snapshot.resolve("Users/alice.xml");
        Files.createDirectories(thing.getParent());
        Files.createDirectories(alice.getParent());
        String thingXml = "<Entities><Things><Thing name=\"T\"/></Things></Entities>";
        Files.writeString(thing, thingXml);
        Files.writeString(alice, "<Entities><Users>" + LIVE_USER + "</Users></Entities>");

        assertEquals(List.of("alice"), UserSync.sanitizeExportIn(snapshot, SECRET_PROPERTIES));
        assertEquals(thingXml, Files.readString(thing));
        assertFalse(Files.readString(alice).contains("passwordHash"));
    }

    @Test
    void collectSplitsUsersFromTrackedFilesOnly() throws Exception {
        Path folder = directory.resolve("project");
        Files.createDirectories(folder.resolve("Users"));
        Files.writeString(
                folder.resolve("Users/all.xml"),
                "<Entities universal=\"password\"><Users><User name=\"a\"/><User name=\"b\"/></Users>"
                        + "<Groups><Group name=\"G\"/></Groups></Entities>");
        Files.writeString(
                folder.resolve("Users/untracked.xml"),
                "<Entities><Users><User name=\"c\"/></Users></Entities>");

        List<UserSync.GitUser> users =
                UserSync.collect(folder, path -> !path.endsWith("untracked.xml"));

        assertEquals(List.of("a", "b"), users.stream().map(UserSync.GitUser::name).toList());
        Document first = parse(users.get(0).document());
        assertEquals("password", first.getDocumentElement().getAttribute("universal"));
        assertEquals(1, count(first, "//User"));
        assertEquals(0, count(first, "//Group"));
    }

    @Test
    void randomPasswordHasEveryCharacterClass() throws Exception {
        String password = UserSync.randomPassword();
        assertEquals(32, password.length());
        assertTrue(password.chars().anyMatch(Character::isUpperCase));
        assertTrue(password.chars().anyMatch(Character::isLowerCase));
        assertTrue(password.chars().anyMatch(Character::isDigit));
        assertTrue(password.chars().anyMatch(c -> !Character.isLetterOrDigit(c)));
        assertNull(UserSync.split("<Entities/>").stream().findFirst().orElse(null));
    }
}
