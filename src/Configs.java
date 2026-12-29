import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.w3c.dom.Element;

/** All ways to start something in a project: those of IntelliJ IDEA, and those that the code itself tells. */
final class Configs {
    /** Texts too: a pattern such as "/**" in one is not the start of a comment. */
    private static final Pattern NO_CODE = Pattern.compile(
        "\"\"\".*?\"\"\"|\"[^\"\\\\\\n]*+(?:\\\\.[^\"\\\\\\n]*+)*+\"|'(?:\\\\.[^']*+|[^'\\\\])'|/\\*.*?\\*/|//[^\\n]*", Pattern.DOTALL);
    private static final Pattern TEST = Pattern.compile("@\\w*Test\\b");
    private static final Pattern MAIN = Pattern.compile("\\bstatic\\s+(?:final\\s+)?void\\s+main\\s*\\(");
    private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");
    private static final Pattern SPRING = Pattern.compile("@SpringBootApplication\\b|\\bSpringApplication\\b");
    private static final int MAX_FILES = 20_000;

    final Project project;
    final Settings settings;
    final List<Config> all = new ArrayList<>();
    /** The one that is chosen in IntelliJ, or null. */
    private Config selected;

    Configs(Project project, Settings settings) throws IOException {
        this.project = project;
        this.settings = settings;
        readIntelliJ();
        List<Config> found = new ArrayList<>();
        if (project.modules.isEmpty()) {
            find(null, project.top, found);
            // Only then is the name of the class not enough. Otherwise what was chosen for it stays.
            var byClass = found.stream().collect(Collectors.groupingBy(config -> config.mainClass));
            for (List<Config> same : byClass.values()) if (same.size() > 1) for (Config config : same) config.place = project.top.relativize(Path.of(config.folder)).toString();
        }
        for (Project.Module module : project.modules) {
            Path code = module.path.resolve("src/main/java");
            int before = found.size();
            if (Files.isDirectory(code)) find(module, code, found);
            boolean isBoot = found.subList(before, found.size()).stream().anyMatch(config -> config.type == Config.Type.SPRING);
            if (module.hasPlugin("quarkus-maven-plugin") && !module.packaging().equals("pom")) {
                found.subList(before, found.size()).clear();
                found.add(make(Config.Type.QUARKUS, module, "", module.name));
            } else if (module.packaging().equals("war") && !isBoot) {
                found.add(make(Config.Type.TOMCAT, module, "", module.name));
            }
        }
        // One from IntelliJ knows more, such as the profile.
        for (Config config : found) {
            boolean isKnown = all.stream().anyMatch(other -> other.fromIntelliJ && other.type == config.type && other.module == config.module && other.mainClass.equals(config.mainClass));
            if (!isKnown) all.add(config);
        }
        all.sort(Comparator.comparing((Config config) -> !config.isApplication()).thenComparing(config -> config.type).thenComparing(config -> config.name));
    }

    private static Config make(Config.Type type, Project.Module module, String mainClass, String name) {
        Config config = new Config();
        config.type = type;
        config.module = module;
        config.mainClass = mainClass;
        config.name = name;
        return config;
    }

    // ---------- from the code ----------

    private void find(Project.Module module, Path code, List<Config> found) throws IOException {
        for (Path file : Project.codeIn(code).stream().limit(MAX_FILES).sorted().toList()) {
            Config config = ofFile(module, file);
            if (config != null) found.add(config);
        }
    }

    /** What the `main` of a file starts, or null when it has none. */
    private Config ofFile(Project.Module module, Path file) throws IOException {
        String text = Syntax.read(file);
        // Most files have none, and this is much faster than the pattern.
        if (!text.contains(" main")) return null;
        text = NO_CODE.matcher(text).replaceAll(" ");
        if (!MAIN.matcher(text).find()) return null;
        String name = file.getFileName().toString().replaceFirst("\\.java$", "");
        Config.Type type = module != null && SPRING.matcher(text).find() ? Config.Type.SPRING : Config.Type.JAVA;
        Config config = make(type, module, className(file, text), name);
        if (module == null) config.folder = file.toString();
        return config;
    }

    static String className(Path file, String text) {
        Matcher found = PACKAGE.matcher(text);
        String name = file.getFileName().toString().replaceFirst("\\.java$", "");
        return found.find() ? found.group(1) + "." + name : name;
    }

    // ---------- from IntelliJ IDEA ----------

    private void readIntelliJ() throws IOException {
        List<Path> files = new ArrayList<>();
        for (String folder : List.of(".idea/runConfigurations", ".run")) {
            if (!Files.isDirectory(project.top.resolve(folder))) continue;
            try (Stream<Path> inFolder = Files.list(project.top.resolve(folder))) {
                inFolder.filter(path -> path.toString().endsWith(".xml")).sorted().forEach(files::add);
            }
        }
        Path workspace = project.top.resolve(".idea/workspace.xml");
        files.add(workspace);
        HashSet<String> ids = new HashSet<>();
        for (Path file : files) {
            for (Element element : Xml.all(Xml.read(file.toFile()), "configuration")) {
                if (element.getAttribute("type").isEmpty() || element.getAttribute("default").equals("true")) continue;
                Config config = ofIntelliJ(element);
                if (config != null && ids.add(config.id())) all.add(config);
            }
        }
        for (Element component : Xml.all(Xml.read(workspace.toFile()), "component")) {
            if (!component.getAttribute("name").equals("RunManager")) continue;
            // Such as "Spring Boot.ShopApplication".
            String chosen = component.getAttribute("selected");
            for (Config config : all) {
                // A test or a goal is never started by a button that promises the application.
                if (config.isApplication() && chosen.endsWith("." + config.name) && chosen.startsWith(kindOf(config))) selected = config;
            }
        }
    }

    /** What IntelliJ calls it. */
    private static String kindOf(Config config) {
        return switch (config.type) {
            case SPRING -> "Spring Boot.";
            case TOMCAT -> "Tomcat Server.";
            case QUARKUS -> "Quarkus";
            default -> "Application.";
        };
    }

    private Config ofIntelliJ(Element element) {
        Config config = new Config();
        config.fromIntelliJ = true;
        config.name = element.getAttribute("name");
        String type = element.getAttribute("type");
        config.vm = option(element, "VM_PARAMETERS");
        config.arguments = option(element, "PROGRAM_PARAMETERS");
        config.folder = option(element, "WORKING_DIRECTORY");
        for (Element variable : Xml.all(element, "env")) {
            String name = variable.getAttribute("name");
            if (name.matches("[A-Za-z_][A-Za-z0-9_]*")) config.environment.put(name, variable.getAttribute("value"));
        }
        switch (type) {
            case "SpringBootApplicationConfigurationType" -> {
                config.type = Config.Type.SPRING;
                config.mainClass = option(element, "SPRING_BOOT_MAIN_CLASS");
                config.profiles = option(element, "ACTIVE_PROFILES");
            }
            case "Application" -> {
                config.type = Config.Type.JAVA;
                config.mainClass = option(element, "MAIN_CLASS_NAME");
            }
            case "JUnit" -> {
                String object = option(element, "TEST_OBJECT");
                if (!object.equals("class") && !object.equals("method")) return null;
                config.type = Config.Type.JUNIT;
                config.mainClass = option(element, "MAIN_CLASS_NAME");
                config.method = option(element, "METHOD_NAME").replaceFirst("\\(.*", "");
            }
            case "MavenRunConfiguration" -> {
                config.type = Config.Type.MAVEN;
                for (Element option : Xml.all(element, "option")) {
                    if (option.getAttribute("name").equals("goals")) {
                        for (Element goal : Xml.children(Xml.child(option, "list"), "option")) config.goals.add(goal.getAttribute("value"));
                    } else if (option.getAttribute("name").equals("workingDirPath")) config.folder = option.getAttribute("value");
                    else if (option.getAttribute("name").equals("cmdOptions")) config.arguments = option.getAttribute("value");
                    else if (option.getAttribute("name").equals("profilesMap")) {
                        List<String> profiles = new ArrayList<>();
                        for (Element entry : Xml.all(option, "entry")) profiles.add((entry.getAttribute("value").equals("false") ? "!" : "") + entry.getAttribute("key"));
                        config.mavenProfiles = String.join(",", profiles);
                    }
                }
                return config.goals.isEmpty() ? null : config;
            }
            case "QuarkusRunConfigurationType", "QsApplicationConfigurationType" -> {
                config.type = Config.Type.QUARKUS;
                config.profiles = option(element, "quarkusProfile");
            }
            case "#com.intellij.j2ee.web.tomcat.TomcatRunConfigurationFactory" -> readTomcat(config, element);
            default -> {
                return null;
            }
        }
        config.module = moduleOf(config, element);
        boolean needsClass = config.type == Config.Type.SPRING || config.type == Config.Type.JAVA || config.type == Config.Type.JUNIT;
        // A configuration can be older than the code.
        return config.module == null || needsClass && config.mainClass.isEmpty() ? null : config;
    }

    private void readTomcat(Config config, Element element) {
        config.type = Config.Type.TOMCAT;
        config.vm = option(element, "COMMON_VM_ARGUMENTS");
        config.arguments = "";
        for (Element option : Xml.all(element, "option")) {
            String value = option.getAttribute("value");
            if (option.getAttribute("name").equals("CONTEXT_PATH") && !value.isEmpty()) config.context = value;
            if (option.getAttribute("name").equals("HTTP_PORT") && value.matches("\\d{1,5}")) config.port = Integer.parseInt(value);
        }
        config.tomcatHome = Tomcat.homeOf(element.getAttribute("APPLICATION_SERVER_NAME"));
    }

    private static String option(Element element, String name) {
        for (Element option : Xml.children(element, "option")) if (option.getAttribute("name").equals(name)) return option.getAttribute("value").trim();
        return "";
    }

    private Project.Module moduleOf(Config config, Element element) {
        if (config.type == Config.Type.TOMCAT) {
            // Such as "shop-web:war exploded".
            for (Element artifact : Xml.all(element, "artifact")) {
                String name = artifact.getAttribute("name").replaceFirst(":.*", "");
                for (Project.Module module : project.modules) if (module.name.equals(name)) return module;
            }
            return project.modules.stream().filter(module -> module.packaging().equals("war")).findFirst().orElse(null);
        }
        // The code tells more surely than the name, which IntelliJ may have changed.
        String file = config.mainClass.replaceFirst("\\$.*", "").replace('.', '/') + ".java";
        String folder = config.type == Config.Type.JUNIT ? "src/test/java" : "src/main/java";
        if (!config.mainClass.isEmpty()) {
            for (Project.Module module : project.modules) if (Files.isRegularFile(module.path.resolve(folder).resolve(file))) return module;
            return null;
        }
        String name = Xml.child(element, "module") == null ? "" : Xml.child(element, "module").getAttribute("name");
        for (Project.Module module : project.modules) if (module.name.equals(name)) return module;
        return null;
    }

    // ---------- choosing ----------

    Config get(String id) {
        for (Config config : all) if (config.id().equals(id)) return config;
        return null;
    }

    /** What "Smart run" starts, or null when there is nothing. */
    Config smart() {
        Config last = get(Project.first(settings.get("last")));
        if (last != null) return last;
        if (selected != null) return selected;
        return all.stream().filter(Config::isApplication).min(Comparator.comparing(this::rank)).orElse(null);
    }

    /** The same as text. */
    String reason(Config smart) {
        if (smart == null) return "";
        if (smart.id().equals(settings.get("last"))) return "started last";
        if (smart == selected) return "chosen in IntelliJ IDEA";
        long applications = all.stream().filter(Config::isApplication).count();
        return applications == 1 ? "the only application" : "fits best";
    }

    /** Lower is better: applications that serve something, and those that are called like the repository. */
    private String rank(Config config) {
        String repository = project.top.getFileName().toString().toLowerCase();
        String module = config.module == null ? "" : config.module.name.toLowerCase();
        int name = module.equals(repository) ? 0 : module.equals(repository + "-api") || module.equals(repository + "-app") ? 1 : module.contains("api") || module.contains("app") ? 2 : 3;
        return config.type.ordinal() + ":" + name + ":" + module + ":" + config.name;
    }

    /** What fits best for a file: its own `main`, its tests, or an application that uses it. */
    Config smart(Path file) throws IOException {
        Project.Module module = project.of(file);
        String text = Syntax.read(file);
        String className = className(file, text);
        // The whole file is meant, not one test in it.
        for (Config config : all) {
            if (config.mainClass.equals(className) && config.module == module && config.method.isEmpty() && (module != null || config.folder.equals(file.toString()))) return config;
        }
        if (module != null && file.startsWith(module.path.resolve("src/test/java"))) {
            if (ofFile(module, file) != null && !TEST.matcher(text).find()) throw new Problem("A main among the tests cannot be started here.");
            Config test = make(Config.Type.JUNIT, module, className, file.getFileName().toString().replaceFirst("\\.java$", ""));
            return test;
        }
        Config own = ofFile(module, file);
        if (own != null || module == null) return own;
        Config smart = smart();
        List<Config> fitting = all.stream().filter(Config::isApplication).filter(config -> config.module != null && project.needs(config.module, module, new HashSet<>())).toList();
        if (fitting.contains(smart)) return smart;
        return fitting.stream().min(Comparator.comparing((Config config) -> config.module != module).thenComparing(this::rank)).orElse(null);
    }

    /** The names of application-NAME.yml and the like. */
    static List<String> profilesOf(Project.Module module) throws IOException {
        Path resources = module == null ? null : module.path.resolve("src/main/resources");
        if (resources == null || !Files.isDirectory(resources)) return List.of();
        TreeSet<String> names = new TreeSet<>();
        Pattern file = Pattern.compile("application-([\\w-]+)\\.(?:ya?ml|properties)");
        try (Stream<Path> files = Files.walk(resources, 3)) {
            files.forEach(path -> {
                Matcher found = file.matcher(path.getFileName().toString());
                if (found.matches()) names.add(found.group(1));
            });
        }
        return List.copyOf(names);
    }
}
