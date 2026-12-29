import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Writes the steps that start something as a script for run.sh. The program then takes the place of
 * the script, so that it gets Ctrl+C itself, and can end in good order.
 */
final class Launch {
    private final Configs configs;
    private final Project project;
    private final Settings settings;
    private final StringBuilder script = new StringBuilder();

    Launch(Configs configs) {
        this.configs = configs;
        project = configs.project;
        settings = configs.settings;
    }

    /** What was changed for one configuration in the panel, or what it has itself. */
    static String effective(Settings settings, Config config, String field, String own) {
        String chosen = settings.get(field + "." + config.id());
        return chosen == null ? own : chosen;
    }

    /** `nonce` is what the debugger is told to wait for, or null to run without one. */
    String of(Config config, String nonce) throws IOException {
        if (config.isApplication() && configs.get(config.id()) != null) settings.set("last", config.id());
        settings.set("trusted", "yes");
        config.profiles = effective(settings, config, "profiles", config.profiles);
        config.vm = effective(settings, config, "vm", config.vm);
        config.arguments = effective(settings, config, "arguments", config.arguments);
        config.mavenProfiles = effective(settings, config, "maven", config.mavenProfiles);

        int wanted = config.module == null ? 0 : config.module.java();
        Jdk jdk = Jdk.choose(settings.get("jdk"), wanted);
        if (jdk == null) throw new Problem("This project needs Java " + wanted + ". Download it in the Java tab.");
        int port = nonce == null ? 0 : freePort();

        line("set", "-e");
        line("started", config.id(), config.name, nonce == null ? "" : nonce);
        line("cd", project.top.toString());
        line("export", "JAVA_HOME=" + jdk.home());
        say(config.name + " · " + titleOf(config) + (config.profiles.isEmpty() ? "" : " · profile " + config.profiles) + " · Java " + jdk.version());
        if (!config.environment.isEmpty()) say("With " + config.environment.size() + (config.environment.size() == 1 ? " variable" : " variables") + " from IntelliJ IDEA.");
        // Those that say what Java is used stay as they are chosen here.
        for (Map.Entry<String, String> variable : config.environment.entrySet()) {
            if (!variable.getKey().equals("JAVA_HOME")) line("export", variable.getKey() + "=" + fill(config, variable.getValue()));
        }

        List<String> vm = new ArrayList<>(Config.split(fill(config, config.vm)));
        String agent = "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:" + port;
        List<String> arguments = Config.split(fill(config, config.arguments));
        switch (config.type) {
            case SPRING, JAVA -> java(config, jdk, vm, arguments, nonce, port, agent);
            case TOMCAT -> tomcat(config, vm, nonce, port);
            case QUARKUS -> {
                List<String> command = maven(config, config.module.root() == config.module ? List.of("quarkus:dev") : List.of("compile", "quarkus:dev"));
                command.add("-Ddebug=" + (nonce == null ? "false" : port));
                if (nonce != null) command.add("-Dsuspend=true");
                if (!config.profiles.isEmpty()) command.add("-Dquarkus.profile=" + config.profiles);
                if (!config.vm.isEmpty()) command.add("-Djvm.args=" + fill(config, config.vm));
                if (!config.arguments.isEmpty()) command.add("-Dquarkus.args=" + fill(config, config.arguments));
                ready(nonce, port);
                exec(command);
            }
            case JUNIT -> {
                List<String> command = maven(config, List.of("test"));
                command.add("-Dtest=" + config.mainClass + (config.method.isEmpty() ? "" : "#" + config.method));
                // Modules that this one needs have no such test.
                command.add("-DfailIfNoTests=false");
                command.add("-Dsurefire.failIfNoSpecifiedTests=false");
                if (!vm.isEmpty()) command.add("-DargLine=" + fill(config, config.vm));
                if (nonce != null) command.add("-Dmaven.surefire.debug=" + agent);
                ready(nonce, port);
                exec(command);
            }
            case MAVEN -> {
                if (nonce != null) throw new Problem("A goal of Maven cannot be debugged here.");
                line("cd", folderOf(config));
                List<String> command = new ArrayList<>(launcher(null));
                if (!config.mavenProfiles.isBlank()) command.add("--activate-profiles=" + config.mavenProfiles);
                command.addAll(arguments);
                command.addAll(config.goals);
                exec(command);
            }
        }
        return script.toString();
    }

    static String titleOf(Config config) {
        return switch (config.type) {
            case SPRING -> "Spring Boot";
            case QUARKUS -> "Quarkus";
            case TOMCAT -> "Tomcat";
            case JAVA -> "Java";
            case JUNIT -> "JUnit";
            case MAVEN -> "Maven";
        };
    }

    // ---------- each kind ----------

    private void java(Config config, Jdk jdk, List<String> vm, List<String> arguments, String nonce, int port, String agent) throws IOException {
        if (config.module == null) {
            compileWithoutMaven(config, jdk);
        } else {
            Path libraries = settings.folder("classpath").resolve(Settings.hash(config.module.folder) + ".runtime");
            List<String> build = maven(config, List.of("compile", "dependency:build-classpath"));
            build.add("-Dmdep.outputFile=" + libraries);
            build.add("-DincludeScope=runtime");
            line(build);
            String classpath = "\"$(cat " + quote(libraries.toString()) + ")\"";
            // A server that is there when it is deployed has to be there now too.
            if (config.module.dependencies.stream().anyMatch(name -> name.endsWith(":provided") && !name.contains("lombok"))) {
                Path provided = libraries.resolveSibling(libraries.getFileName().toString().replace("runtime", "compile"));
                List<String> again = maven(config, List.of("compile", "dependency:build-classpath"));
                again.add("-Dmdep.outputFile=" + provided);
                again.add("-DincludeScope=compile");
                again.add("--quiet");
                line(again);
                classpath += ":\"$(cat " + quote(provided.toString()) + ")\"";
            }
            // Not an argument: it can be too long for that, and Java 8 reads no files with arguments.
            script.append("export CLASSPATH=").append(quote(config.module.path.resolve("target/classes").toString())).append(':').append(classpath).append('\n');
            line("cd", folderOf(config));
        }
        List<String> command = new ArrayList<>(List.of(jdk.home() + "/bin/java"));
        if (nonce != null) command.add(agent);
        command.addAll(vm);
        if (config.type == Config.Type.SPRING && !config.profiles.isEmpty()) command.add("-Dspring.profiles.active=" + config.profiles);
        command.add(config.mainClass);
        command.addAll(arguments);
        ready(nonce, port);
        exec(command);
    }

    /** `config.folder` has the file here. Other files are found by their packages. */
    private void compileWithoutMaven(Config config, Jdk jdk) throws IOException {
        Path file = Path.of(config.folder);
        Path root = file.getParent();
        for (int depth = config.mainClass.split("\\.").length - 1; depth > 0 && root.getParent() != null; depth--) root = root.getParent();
        // Two classes of the same name would replace each other.
        Path classes = settings.folder(config.place.isEmpty() ? "classes" : "classes-" + Settings.hash(config.place));
        List<String> libraries = new ArrayList<>(List.of(classes.toString()));
        for (String folder : List.of("lib", "libs")) if (Files.isDirectory(project.top.resolve(folder))) libraries.add(project.top.resolve(folder) + "/*");
        String classpath = String.join(":", libraries);
        line(jdk.home() + "/bin/javac", "-g", "-encoding", "UTF-8", "-d", classes.toString(), "-sourcepath", root.toString(), "-classpath", classpath, file.toString());
        line("export", "CLASSPATH=" + classpath);
    }

    private void tomcat(Config config, List<String> vm, String nonce, int port) throws IOException {
        Tomcat tomcat = Tomcat.choose(config, project.top);
        if (tomcat == null) {
            String wanted = Tomcat.isJakarta(config.module) ? "10 or later" : "9 or earlier";
            throw new Problem("No Tomcat " + wanted + " was found. Unpack one from https://tomcat.apache.org into your home folder, or add it to IntelliJ IDEA.");
        }
        List<String> build = maven(config, List.of("package"));
        build.add("-DskipTests");
        line(build);
        // Maven unpacks it beside the .war file, under the name that the project gives it.
        String name = config.module.fill(Xml.text(config.module.pom, "build", "finalName"));
        Path target = config.module.path.resolve("target");
        String war = target.resolve(Project.first(name, config.module.name + "-" + config.module.fill("${project.version}"))).toString();
        Path base = Tomcat.base(config, tomcat, settings, war);
        script.append("[ -d ").append(quote(war + "/WEB-INF")).append(" ] || { echo ").append(quote("Maven made no folder " + war + ".")).append(" >&2; exit 1; }\n");
        if (!config.profiles.isEmpty()) vm.add("-Dspring.profiles.active=" + config.profiles);
        line("export", "CATALINA_HOME=" + tomcat.home());
        line("export", "CATALINA_BASE=" + base);
        // catalina.sh reads this as a part of a script.
        line("export", "CATALINA_OPTS=" + String.join(" ", vm.stream().map(Launch::quote).toList()));
        say("Tomcat " + tomcat.version() + " · http://localhost:" + config.port + (config.context.startsWith("/") ? "" : "/") + config.context);
        if (nonce == null) {
            exec(List.of("/bin/sh", tomcat.home() + "/bin/catalina.sh", "run"));
            return;
        }
        line("export", "JPDA_ADDRESS=127.0.0.1:" + port);
        line("export", "JPDA_SUSPEND=y");
        ready(nonce, port);
        exec(List.of("/bin/sh", tomcat.home() + "/bin/catalina.sh", "jpda", "run"));
    }

    // ---------- parts of the script ----------

    /** Maven for one module and what it needs, started where all of them are known. */
    private List<String> maven(Config config, List<String> goals) {
        return maven(project, config.module, config.mavenProfiles, goals);
    }

    static List<String> maven(Project project, Project.Module module, String profiles, List<String> goals) {
        Project.Module root = module.root();
        List<String> command = new ArrayList<>(launcher(project, root.path));
        command.add("--file=" + root.path.resolve("pom.xml"));
        if (module != root) {
            command.add("--projects=" + root.path.relativize(module.path));
            command.add("--also-make");
        }
        if (!profiles.isBlank()) command.add("--activate-profiles=" + profiles.replaceAll("\\s", ""));
        command.addAll(goals);
        return command;
    }

    private List<String> launcher(Project.Module module) {
        return launcher(project, module == null ? project.top : module.path);
    }

    /** What was chosen for the project in the tab of the plugin for Maven, such as "profiles". Empty when nothing was. */
    static String chosen(Project project, String name) {
        try {
            // It names the file as "pwd -P | shasum" does, which is with the end of the line.
            byte[] sum = MessageDigest.getInstance("SHA-1").digest((project.top + "\n").getBytes(StandardCharsets.UTF_8));
            Path file = Path.of(System.getenv("AIO_DATA")).resolveSibling("aio-maven/projects").resolve(HexFormat.of().formatHex(sum));
            if (!Files.exists(file)) return "";
            return Files.readAllLines(file).stream().filter(line -> line.startsWith(name + "\t")).map(line -> line.substring(name.length() + 1)).findFirst().orElse("");
        } catch (IOException unreadable) {
            return "";
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The one that was chosen, the wrapper of the project, or a Maven that is found on this Mac. */
    static List<String> launcher(Project project, Path folder) {
        List<Path> places = new ArrayList<>(List.of(folder.resolve("mvnw"), project.top.resolve("mvnw")));
        String chosen = chosen(project, "maven");
        if (chosen.startsWith("/")) places.add(0, Path.of(chosen));
        for (String part : System.getenv().getOrDefault("PATH", "").split(":")) if (!part.isEmpty()) places.add(Path.of(part, "mvn"));
        places.add(Path.of("/opt/homebrew/bin/mvn"));
        places.add(Path.of("/usr/local/bin/mvn"));
        // Those that the plugin for Maven downloaded, and the one in IntelliJ.
        Path downloaded = Path.of(System.getProperty("user.home"), "Library/Application Support/aio-maven/versions");
        if (Files.isDirectory(downloaded)) {
            try (Stream<Path> versions = Files.list(downloaded)) {
                versions.sorted((a, b) -> Jdk.compare(b.getFileName().toString().replaceAll("[^\\d.]", ""), a.getFileName().toString().replaceAll("[^\\d.]", ""))).forEach(path -> places.add(path.resolve("bin/mvn")));
            } catch (IOException unreadable) {
                // Then there is maybe another one.
            }
        }
        places.add(Path.of("/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn"));
        for (Path place : places) {
            if (Files.isRegularFile(place)) return Files.isExecutable(place) ? List.of(place.toString()) : List.of("/bin/sh", place.toString());
        }
        throw new Problem("There is no Maven on this Mac. The plugin github.com/work-aio/aio-plugins-java-maven can download one.");
    }

    /** What IntelliJ writes for folders. */
    private String fill(Config config, String text) {
        String module = config.module == null ? project.top.toString() : config.module.path.toString();
        return text.replace("$PROJECT_DIR$", project.top.toString()).replace("$USER_HOME$", System.getProperty("user.home"))
            .replace("$MODULE_WORKING_DIR$", module).replace("%MODULE_WORKING_DIR%", module).replace("$MODULE_DIR$", module);
    }

    private String folderOf(Config config) {
        return fill(config, Project.first(config.folder, project.top.toString()).replaceFirst("^file://", ""));
    }

    /** Tells attach that the debugger may come. */
    private void ready(String nonce, int port) throws IOException {
        if (nonce == null) return;
        say("Waiting for the debugger on port " + port + ". In the Java tab it comes by itself; otherwise right-click the project and choose \"Java: Attach debugger\".");
        // One for its own debugger, and one for whoever asks for the last program.
        for (String of : List.of(nonce, "")) {
            script.append("printf '%s\\n' ").append(quote(nonce)).append(' ').append(port).append(" > ").append(quote(Debugger.state(settings, of).toString())).append('\n');
        }
    }

    /** Any one: it is only taken once the code is compiled, and until then another program may look for one too. */
    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private void say(String text) {
        line("echo", text);
    }

    private void line(String... words) {
        line(List.of(words));
    }

    private void line(List<String> words) {
        script.append(String.join(" ", words.stream().map(Launch::quote).toList())).append('\n');
    }

    private void exec(List<String> command) {
        script.append("exec ");
        line(command);
    }

    static String quote(String text) {
        return text.matches("[A-Za-z0-9_./:=@%+-]+") ? text : "'" + text.replace("'", "'\\''") + "'";
    }
}
