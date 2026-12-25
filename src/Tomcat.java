import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.w3c.dom.Element;

/** A Tomcat on this Mac. */
record Tomcat(String version, String home) {
    private static final Pattern VERSION = Pattern.compile("Apache Tomcat Version (\\d+\\.\\d+(?:\\.\\d+)?)");
    private static final Path USER = Path.of(System.getProperty("user.home"));

    int major() {
        return Jdk.major(version);
    }

    /** Null when there is no Tomcat in the folder. */
    static Tomcat in(Path home) {
        if (!Files.isRegularFile(home.resolve("bin/catalina.sh")) || !Files.isRegularFile(home.resolve("lib/catalina.jar"))) return null;
        try {
            Matcher notes = VERSION.matcher(Files.readString(home.resolve("RELEASE-NOTES")));
            if (notes.find()) return new Tomcat(notes.group(1), home.toString());
        } catch (IOException none) {
            // Homebrew leaves that file out.
        }
        Matcher name = Pattern.compile("(\\d+\\.\\d+\\.\\d+)").matcher(real(home).toString());
        return new Tomcat(name.find() ? name.group(1) : "0", home.toString());
    }

    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException gone) {
            return path;
        }
    }

    private static List<Element> servers() {
        List<Element> servers = new ArrayList<>();
        Path settings = USER.resolve("Library/Application Support/JetBrains");
        if (!Files.isDirectory(settings)) return servers;
        try (Stream<Path> versions = Files.list(settings)) {
            versions.sorted(Comparator.reverseOrder()).forEach(version -> {
                Element file = Xml.read(version.resolve("options/javaeeAppServers.xml").toFile());
                for (Element option : Xml.all(file, "option")) if (option.getAttribute("name").equals("CATALINA_HOME")) servers.add(option);
            });
        } catch (IOException unreadable) {
            // Then only those in usual folders are found.
        }
        return servers;
    }

    private static Path homeIn(Element option) {
        return Path.of(option.getAttribute("value").replace("$USER_HOME$", USER.toString()));
    }

    /** The folder of a server that IntelliJ calls by this name, or an empty text. */
    static String homeOf(String name) {
        for (Element option : servers()) {
            for (var node = option.getParentNode(); node instanceof Element element; node = element.getParentNode()) {
                boolean isNamed = element.getAttribute("NAME").equals(name) || element.getAttribute("name").equals(name);
                if (isNamed && in(homeIn(option)) != null) return homeIn(option).toString();
            }
        }
        return "";
    }

    /** All that are found, the newest first. `project` tells which folders may be looked into without a question of macOS. */
    static List<Tomcat> all(Path project) {
        List<Path> places = new ArrayList<>();
        for (Element option : servers()) places.add(homeIn(option));
        List<Path> parents = new ArrayList<>(List.of(USER, Path.of("/opt"), Path.of("/usr/local"), Path.of("/Library"), USER.resolve("tools"), USER.resolve("servers")));
        if (project.startsWith(USER.resolve("Documents"))) parents.add(USER.resolve("Documents"));
        for (Path parent : parents) addFrom(parent, "", places);
        addFrom(Path.of("/opt/homebrew/opt"), "libexec", places);
        addFrom(Path.of("/usr/local/opt"), "libexec", places);
        List<Tomcat> found = new ArrayList<>();
        for (Path place : places) {
            Tomcat tomcat = in(place);
            if (tomcat != null && found.stream().noneMatch(other -> real(Path.of(other.home)).equals(real(place)))) found.add(tomcat);
        }
        found.sort((a, b) -> Jdk.compare(b.version, a.version));
        return found;
    }

    private static void addFrom(Path parent, String inside, List<Path> places) {
        if (!Files.isDirectory(parent)) return;
        try (Stream<Path> folders = Files.list(parent)) {
            folders.filter(path -> path.getFileName().toString().toLowerCase().contains("tomcat")).map(path -> path.resolve(inside)).forEach(places::add);
        } catch (IOException unreadable) {
            // Nothing to be found there.
        }
    }

    /** The one for a module: Tomcat 10 and later only know jakarta.servlet, and earlier ones only javax.servlet. */
    static Tomcat choose(Config config, Path project) throws IOException {
        if (!config.tomcatHome.isEmpty()) return in(Path.of(config.tomcatHome));
        boolean isNew = isJakarta(config.module);
        return all(project).stream().filter(tomcat -> tomcat.major() >= 10 == isNew).findFirst().orElse(null);
    }

    static boolean isJakarta(Project.Module module) throws IOException {
        Path code = module.path.resolve("src/main/java");
        Pattern servlet = Pattern.compile("\\b(javax|jakarta)\\.servlet\\b");
        if (Files.isDirectory(code)) {
            try (Stream<Path> files = Files.walk(code)) {
                for (Path file : (Iterable<Path>) files.filter(path -> path.toString().endsWith(".java"))::iterator) {
                    Matcher found = servlet.matcher(new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1));
                    if (found.find()) return found.group(1).equals("jakarta");
                }
            }
        }
        return module.java() >= 17;
    }

    /** Makes a folder with the settings for one application, so that the Tomcat itself stays as it is. */
    static Path base(Config config, Tomcat tomcat, Settings settings, String war) throws IOException {
        Path base = settings.folder("tomcat-" + Settings.hash(config.id()));
        for (String folder : List.of("conf", "logs", "temp", "work", "webapps")) Files.createDirectories(base.resolve(folder));
        try (Stream<Path> files = Files.list(Path.of(tomcat.home, "conf"))) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                Files.copy(file, base.resolve("conf").resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        Path server = base.resolve("conf/server.xml");
        String text = Files.readString(server)
            // Nobody can stop it over the network, and two can run at once.
            .replaceFirst("<Server port=\"-?\\d+\"", "<Server port=\"-1\"")
            .replaceFirst("(<Connector port=\")\\d+(\" protocol=\"HTTP/1\\.1\")", "$1" + config.port + "$2");
        Files.writeString(server, text);

        Path contexts = Files.createDirectories(base.resolve("conf/Catalina/localhost"));
        try (Stream<Path> old = Files.list(contexts)) {
            for (Path file : (Iterable<Path>) old::iterator) Files.delete(file);
        }
        String name = config.context.replaceAll("^/+|/+$", "").replace('/', '#');
        String escaped = war.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
        Files.writeString(contexts.resolve((name.isEmpty() ? "ROOT" : name) + ".xml"), "<Context docBase=\"" + escaped + "\"/>\n");
        return base;
    }
}
