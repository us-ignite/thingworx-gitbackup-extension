package org.us_ignite.thingworx.jgit.extension;

import com.thingworx.entities.RootEntity;
import com.thingworx.entities.utils.EntityUtilities;
import com.thingworx.metadata.FieldDefinition;
import com.thingworx.relationships.RelationshipTypes.ThingworxRelationshipTypes;
import com.thingworx.security.context.SecurityContext;
import com.thingworx.things.Thing;
import com.thingworx.thingshape.ThingShape;
import com.thingworx.types.BaseTypes;
import com.thingworx.webservices.context.ThreadLocalContext;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.StringWriter;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Keeps PASSWORD values, and every table that contains one, on the server they belong to, for every
 * entity type.
 *
 * <p>The rule has no exceptions: {@link #remove} leaves them out of Git, and an import keeps what
 * the server has. The platform's source-control export only blanks PASSWORD values, and its import
 * then writes those blanks over the live ones.
 *
 * <p>The platform keeps the live value of a property that is not in the imported file, but resets a
 * configuration table that is not, and a User's {@code UserExtensions} is one. So {@link #restore}
 * puts those live tables and values back into the file that is imported.
 *
 * <p>Live secrets are copied in their server-encrypted form and never decrypted.
 */
final class EntitySecrets {
    static final String USER_EXTENSIONS = "UserExtensions";

    private EntitySecrets() {}

    /** Whether a property of an entity is defined as a secret; see {@link #DEFINITIONS}. */
    interface Definitions {
        boolean isSecret(String entityTag, String entityName, String property);

        /** Whether a DataShape has a PASSWORD field. */
        default boolean isSecretShape(String dataShape) {
            return hasPasswordField(dataShape);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Export
    // ---------------------------------------------------------------------------------------

    /** Removes the secrets from every entity file below {@code folder}. */
    static void removeIn(Path folder, Definitions definitions) throws Exception {
        List<File> files = new ArrayList<>();
        FileRepositoryManager.collectXmlFilesOnDisk(folder.toFile(), files);
        for (File file : files) {
            String xml = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            if (!xml.contains("PASSWORD")
                    && !xml.contains("aspect.dataShape")
                    && !xml.contains("<ThingProperties>")) continue;
            Document document;
            try {
                document = parse(xml);
            } catch (SAXException e) {
                // Not readable as XML; the exporter has already blanked its PASSWORD values.
                continue;
            }
            boolean changed = false;
            for (Element entity : entities(document)) changed |= remove(entity, definitions);
            // The file goes to Git: keep the exporter's format so only the removed lines differ.
            if (changed) {
                Files.writeString(
                        file.toPath(), PlatformXml.format(document), StandardCharsets.UTF_8);
            }
        }
    }

    /**
     * Removes the secrets from one entity.
     *
     * @return whether anything was removed
     */
    static boolean remove(Element entity, Definitions definitions) {
        boolean changed = false;
        for (Element property : children(child(entity, "ThingProperties"), null)) {
            if (isSecret(entity, property, property.getTagName(), definitions)) {
                property.getParentNode().removeChild(property);
                changed = true;
            }
        }
        for (Element table : tables(entity)) {
            if (isUserExtensions(entity, table)) {
                Element rows = child(table, "Rows");
                for (Element row : children(rows, "Row")) {
                    if (isSecret(entity, row, rowName(row), definitions)) {
                        rows.removeChild(row);
                        changed = true;
                    }
                }
            } else if (hasSecretField(table, definitions)) {
                table.getParentNode().removeChild(table);
                changed = true;
            }
        }
        return changed;
    }

    // ---------------------------------------------------------------------------------------
    // Import
    // ---------------------------------------------------------------------------------------

    /**
     * The document to import for entities from Git: without the secrets Git may hold, and with the
     * live ones.
     *
     * @return the XML, unchanged when it has no secrets and no live ones belong in it
     */
    static String prepareImport(String xml, Definitions definitions, Live live) throws Exception {
        Document document = parse(xml);
        boolean changed = false;
        boolean restored = false;
        for (Element entity : entities(document)) {
            changed |= remove(entity, definitions);
            String current =
                    live.read(
                            ((Element) entity.getParentNode()).getTagName(),
                            entity.getAttribute("name"));
            if (current == null) continue;
            restored |= restore(entity, parse(current).getDocumentElement(), definitions);
        }
        if (restored) markEncrypted(document);
        return changed || restored ? serialize(document) : xml;
    }

    /** Reads live entities; {@link #readLive} on the platform. */
    interface Live {
        /** The entity's XML with its encrypted secrets, or {@code null} when it does not exist. */
        String read(String collection, String name) throws Exception;
    }

    /**
     * Puts the live secrets into an entity from Git, after {@link #remove}. The document must then
     * be marked with {@link #markEncrypted}.
     *
     * @return whether anything was added
     */
    static boolean restore(Element entity, Element live, Definitions definitions) {
        boolean changed = false;
        for (Element liveTable : tables(live)) {
            String name = liveTable.getAttribute("name");
            String container = ((Element) liveTable.getParentNode()).getTagName();
            Element table = null;
            for (Element candidate : children(child(entity, container), liveTable.getTagName())) {
                if (name.equals(candidate.getAttribute("name"))) table = candidate;
            }
            if (isUserExtensions(live, liveTable)) {
                changed |= restoreExtensions(entity, container, table, liveTable, definitions);
            } else if (hasSecretField(liveTable, definitions)) {
                if (children(child(liveTable, "Rows"), "Row").isEmpty()) continue;
                if (removedFromDefinitions(entity, live, name)) continue;
                if (table != null) table.getParentNode().removeChild(table);
                append(entity, container, liveTable);
                changed = true;
            }
        }
        return changed;
    }

    /** Whether Git removed a table that the live entity itself defines. */
    private static boolean removedFromDefinitions(Element entity, Element live, String table) {
        return definesTable(live, table) && !definesTable(entity, table);
    }

    private static boolean definesTable(Element entity, String table) {
        for (Element definition : children(child(entity, "ConfigurationTableDefinitions"), null)) {
            if (table.equals(definition.getAttribute("name"))) return true;
        }
        return false;
    }

    /** Adds the live extension properties that are secret or that the Git copy does not have. */
    private static boolean restoreExtensions(
            Element entity,
            String container,
            Element table,
            Element liveTable,
            Definitions definitions) {
        if (table == null) {
            append(entity, container, liveTable);
            return true;
        }
        Element rows = child(table, "Rows");
        if (rows == null) {
            rows = entity.getOwnerDocument().createElement("Rows");
            table.appendChild(rows);
        }
        boolean changed = false;
        for (Element liveRow : children(child(liveTable, "Rows"), "Row")) {
            String property = rowName(liveRow);
            boolean secret = isSecret(entity, liveRow, property, definitions);
            boolean present = false;
            for (Element row : children(rows, "Row")) {
                if (!property.equals(rowName(row))) continue;
                if (secret) rows.removeChild(row);
                else present = true;
            }
            if (present) continue;
            rows.appendChild(entity.getOwnerDocument().importNode(liveRow, true));
            changed = true;
        }
        return changed;
    }

    private static void append(Element entity, String container, Element table) {
        Element tables = child(entity, container);
        if (tables == null) {
            tables = entity.getOwnerDocument().createElement(container);
            entity.appendChild(tables);
        }
        tables.appendChild(entity.getOwnerDocument().importNode(table, true));
    }

    /**
     * Marks the PASSWORD values in a document as encrypted by this server, so an import stores them
     * unchanged. {@code universal} must be empty: {@code password} and {@code sourceControl} both
     * make the platform encrypt them a second time. The document also needs a version, which
     * ThingWorx 10.2 leaves out of source-control exports: without one the platform takes the
     * values for an old format and discards them.
     */
    static void markEncrypted(Document document) {
        Element root = document.getDocumentElement();
        root.setAttribute("universal", "");
        if (!root.getAttribute("majorVersion").isBlank()) return;
        String major = "9";
        String minor = "0";
        try {
            // Present on every supported platform (9.6 to 10.2) but not in the extension SDK.
            Class<?> version =
                    Class.forName(
                            "com.thingworx.platform.common.VersionInfo",
                            true,
                            RootEntity.class.getClassLoader());
            String runningMajor = String.valueOf(version.getField("MAJOR_VERSION").get(null));
            String runningMinor = String.valueOf(version.getField("MINOR_VERSION").get(null));
            if (runningMajor.matches("\\d+") && runningMinor.matches("\\d+")) {
                major = runningMajor;
                minor = runningMinor;
            }
        } catch (ReflectiveOperationException | LinkageError e) {
            // 9.0 already uses the current format.
        }
        root.setAttribute("majorVersion", major);
        root.setAttribute("minorVersion", minor);
    }

    // ---------------------------------------------------------------------------------------
    // Platform access
    // ---------------------------------------------------------------------------------------

    /** Looks properties up on the live Thing, or on the UserExtensions shape for a User. */
    static final Definitions DEFINITIONS =
            (entityTag, entityName, property) -> {
                if ("User".equals(entityTag)) {
                    return EntityUtilities.findEntityDirect(
                                            USER_EXTENSIONS, ThingworxRelationshipTypes.ThingShape)
                                    instanceof ThingShape shape
                            && isSecret(shape.getEffectivePropertyDefinition(property));
                }
                return "Thing".equals(entityTag)
                        && EntityUtilities.findEntityDirect(
                                        entityName, ThingworxRelationshipTypes.Thing)
                                instanceof Thing thing
                        && isSecret(thing.getInstancePropertyDefinition(property));
            };

    /** Whether a property or field is a PASSWORD, or an INFOTABLE with a PASSWORD field. */
    static boolean isSecret(FieldDefinition definition) {
        if (definition == null) return false;
        if (definition.getBaseType() == BaseTypes.PASSWORD) return true;
        if (definition.getBaseType() != BaseTypes.INFOTABLE || !definition.hasDataShape()) {
            return false;
        }
        return hasPasswordField(definition.getDataShapeName());
    }

    private static boolean hasPasswordField(String shapeName) {
        if (!(EntityUtilities.findEntityDirect(shapeName, ThingworxRelationshipTypes.DataShape)
                instanceof com.thingworx.datashape.DataShape dataShape)) return false;
        for (FieldDefinition field : dataShape.getFields().getOrderedFieldsByOrdinal()) {
            if (field.getBaseType() == BaseTypes.PASSWORD) return true;
        }
        return false;
    }

    /**
     * The live entity's XML as the platform writes it for a full export, server-encrypted PASSWORD
     * values included, or {@code null} when it does not exist. It is read as the super user, so
     * secrets the caller may not read are still preserved; they never leave the server.
     */
    static String readLive(String collection, String name) throws Exception {
        RootEntity entity = null;
        for (ThingworxRelationshipTypes type : ThingworxRelationshipTypes.values()) {
            if (!SyncedEntityTypes.SELECTABLE.contains(collection)) break;
            if (!collection.equals(SyncedEntityTypes.collectionOf(type))) continue;
            entity = EntityUtilities.findEntityDirect(name, type);
            break;
        }
        return entity == null ? null : readLive(entity);
    }

    /**
     * {@code RootEntity.toXML} and {@code SerializationOptions} are not in the extension SDK but
     * exist unchanged from 9.6 to 10.2.
     */
    static String readLive(RootEntity entity) throws Exception {
        SecurityContext previous = ThreadLocalContext.getSecurityContext();
        ThreadLocalContext.setSecurityContext(SecurityContext.createSuperUserContext());
        try {
            ClassLoader loader = RootEntity.class.getClassLoader();
            Class<?> options =
                    Class.forName("com.thingworx.common.utils.SerializationOptions", true, loader);
            Class<?> option =
                    Class.forName("com.thingworx.common.utils.SerializationOption", true, loader);
            Object none =
                    options.getConstructor(option.arrayType())
                            .newInstance((Object) Array.newInstance(option, 0));
            Document document = SafeXml.newDocumentBuilder().newDocument();
            Object element =
                    ((CompletableFuture<?>)
                                    entity.getClass()
                                            .getMethod(
                                                    "toXML", Document.class, String.class, options)
                                            .invoke(
                                                    entity,
                                                    document,
                                                    entity.getEntityType().name(),
                                                    none))
                            .get();
            document.appendChild((Node) element);
            return serialize(document);
        } finally {
            ThreadLocalContext.setSecurityContext(previous);
        }
    }

    // ---------------------------------------------------------------------------------------
    // XML helpers
    // ---------------------------------------------------------------------------------------

    /**
     * Whether a property value is secret, by its definition or by the fields its table carries.
     * Either can be missing: a table created from an empty default has no fields, and the property
     * may not be defined on this server.
     */
    private static boolean isSecret(
            Element entity, Element value, String property, Definitions definitions) {
        if (hasSecretField(value, definitions)) return true;
        Element own = child(child(entity, "ThingShape"), "PropertyDefinitions");
        for (Element definition : children(own, "PropertyDefinition")) {
            if (property.equals(definition.getAttribute("name"))
                    && isSecret(definition, definitions)) return true;
        }
        return definitions.isSecret(entity.getTagName(), entity.getAttribute("name"), property);
    }

    /** Whether a table, or a table inside its rows, has a PASSWORD field. */
    private static boolean hasSecretField(Element table, Definitions definitions) {
        NodeList fields = table.getElementsByTagName("FieldDefinition");
        for (int i = 0; i < fields.getLength(); i++) {
            if (isSecret((Element) fields.item(i), definitions)) return true;
        }
        return false;
    }

    /** {@link #isSecret(FieldDefinition)} for a definition in XML. */
    private static boolean isSecret(Element definition, Definitions definitions) {
        String type = definition.getAttribute("baseType");
        if ("PASSWORD".equals(type)) return true;
        String dataShape = definition.getAttribute("aspect.dataShape");
        return "INFOTABLE".equals(type)
                && !dataShape.isBlank()
                && definitions.isSecretShape(dataShape);
    }

    /** Every entity of an {@code <Entities>} document. */
    static List<Element> entities(Document document) {
        List<Element> result = new ArrayList<>();
        Element root = document.getDocumentElement();
        if (!"Entities".equals(root.getTagName())) return result;
        for (Element collection : children(root, null)) result.addAll(children(collection, null));
        return result;
    }

    /** The entity's configuration tables, and the shared ones of a ThingTemplate. */
    private static List<Element> tables(Element entity) {
        List<Element> result = new ArrayList<>();
        for (Element container : children(entity, null)) {
            if (container.getTagName().endsWith("ConfigurationTables")) {
                result.addAll(children(container, null));
            }
        }
        return result;
    }

    private static boolean isUserExtensions(Element entity, Element table) {
        return "User".equals(entity.getTagName())
                && USER_EXTENSIONS.equals(table.getAttribute("name"));
    }

    private static String rowName(Element row) {
        Element name = child(row, "name");
        return name == null ? "" : name.getTextContent().trim();
    }

    static Element child(Element parent, String name) {
        List<Element> found = children(parent, name);
        return found.isEmpty() ? null : found.get(0);
    }

    /** The child elements with a tag name, or all of them when it is {@code null}. */
    static List<Element> children(Element parent, String name) {
        List<Element> result = new ArrayList<>();
        if (parent == null) return result;
        for (Node c = parent.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (c instanceof Element e && (name == null || name.equals(e.getTagName()))) {
                result.add(e);
            }
        }
        return result;
    }

    static Document parse(String xml) throws Exception {
        return SafeXml.newDocumentBuilder()
                .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    static String serialize(Document document) throws Exception {
        var transformer = TransformerFactory.newInstance().newTransformer();
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        StringWriter out = new StringWriter();
        transformer.transform(new DOMSource(document), new StreamResult(out));
        return out.toString();
    }
}
