import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One way to start something. */
final class Config {
    enum Type { SPRING, QUARKUS, TOMCAT, JAVA, JUNIT, MAVEN }

    Type type;
    String name = "";
    boolean fromIntelliJ;
    /** Null for a project without a pom.xml. */
    Project.Module module;
    String mainClass = "";
    /** Only for a test: the method, or empty for the whole class. */
    String method = "";
    /** Profiles of Spring or Quarkus, with commas between them. */
    String profiles = "";
    /** Options and arguments as they are written, with quotes around those that have spaces. */
    String vm = "";
    String arguments = "";
    /** Never shown: passwords can be in there. */
    final Map<String, String> environment = new LinkedHashMap<>();
    /** Empty for the top of the repository. */
    String folder = "";
    /** The file, when others without a module have the same class. */
    String place = "";
    String mavenProfiles = "";
    final List<String> goals = new ArrayList<>();
    /** Only for Tomcat. */
    String context = "/";
    int port = 8080;
    String tomcatHome = "";

    String id() {
        String place = module == null ? this.place : module.folder;
        return (fromIntelliJ ? "intellij" : "found") + ":" + type.name().toLowerCase() + ":" + (fromIntelliJ ? name : place + ":" + mainClass);
    }

    boolean isApplication() {
        return type != Type.JUNIT && type != Type.MAVEN;
    }

    /** Splits like a shell, but fills nothing in. */
    static List<String> split(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder part = null;
        char quote = 0;
        for (int index = 0; index < text.length(); index++) {
            char letter = text.charAt(index);
            if (quote != 0) {
                if (letter == quote) quote = 0;
                else if (letter == '\\' && quote == '"' && index + 1 < text.length() && "\"\\".indexOf(text.charAt(index + 1)) >= 0) part.append(text.charAt(++index));
                else part.append(letter);
            } else if (Character.isWhitespace(letter)) {
                if (part != null) parts.add(part.toString());
                part = null;
            } else {
                if (part == null) part = new StringBuilder();
                if (letter == '"' || letter == '\'') quote = letter;
                else if (letter == '\\' && index + 1 < text.length()) part.append(text.charAt(++index));
                else part.append(letter);
            }
        }
        if (part != null) parts.add(part.toString());
        return parts;
    }
}
