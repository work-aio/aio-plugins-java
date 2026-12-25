import java.io.File;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** Reads the XML of others: nothing that it names elsewhere is loaded. */
final class Xml {
    private Xml() {}

    /** The top element, or null when the file is not there or cannot be read. */
    static Element read(File file) {
        if (!file.isFile()) return null;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(null);
            return builder.parse(file).getDocumentElement();
        } catch (Exception problem) {
            return null;
        }
    }

    static List<Element> children(Element parent, String name) {
        List<Element> found = new ArrayList<>();
        for (Node node = parent == null ? null : parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && element.getTagName().equals(name)) found.add(element);
        }
        return found;
    }

    /** What is at the end of a path of names, or null. */
    static Element child(Element parent, String... path) {
        Element found = parent;
        for (String name : path) {
            List<Element> next = children(found, name);
            if (next.isEmpty()) return null;
            found = next.get(0);
        }
        return found;
    }

    static String text(Element parent, String... path) {
        Element found = child(parent, path);
        return found == null ? "" : found.getTextContent().trim();
    }

    /** All elements with this name, however deep. */
    static List<Element> all(Element parent, String name) {
        List<Element> found = new ArrayList<>();
        if (parent == null) return found;
        var nodes = parent.getElementsByTagName(name);
        for (int index = 0; index < nodes.getLength(); index++) found.add((Element) nodes.item(index));
        return found;
    }
}
