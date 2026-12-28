import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Started by java.sh in the folder of the project, with what to do as the first argument. */
public final class Main {
    private static final List<String> FIELDS = List.of("profiles", "vm", "arguments", "maven");

    private Main() {}

    public static void main(String[] arguments) throws Exception {
        try {
            run(arguments);
        } catch (Problem problem) {
            System.err.println(problem.getMessage());
            System.exit(1);
        }
    }

    private static void run(String[] arguments) throws IOException, InterruptedException {
        Path top = Path.of("").toRealPath();
        Project project = new Project(top);
        Settings settings = new Settings(top);
        switch (arguments[0]) {
            case "find" -> System.out.println(Json.write(find(new Configs(project, settings))));
            case "choose" -> choose(settings, Json.readObject(input()));
            case "plan" -> plan(new Configs(project, settings), arguments);
            case "attach" -> new Debugger(project, settings).attach(arguments.length > 1 ? arguments[1] : "");
            case "breakpoint" -> new Debugger(project, settings).toggle(Path.of(arguments[1]).toRealPath(), Integer.parseInt(arguments[2]));
            case "unbreak" -> new Debugger(project, settings).remove(input().trim());
            case "syntax" -> Syntax.check(project, settings, Path.of(arguments[1]).toRealPath());
            case "source" -> new Sources(project, settings).answer(input());
            default -> throw new Problem("There is nothing called " + arguments[0] + ".");
        }
    }

    private static String input() throws IOException {
        return new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
    }

    /** plan FILE run|debug "id" or "id, tab, nonce"; or plan FILE run|debug file PATH. */
    private static void plan(Configs configs, String[] arguments) throws IOException {
        boolean isDebug = arguments[2].equals("debug");
        String nonce = isDebug ? "menu" : null;
        Config config;
        if (arguments[3].equals("file")) {
            config = configs.smart(Path.of(arguments[4]).toRealPath());
            if (config == null) throw new Problem("Nothing was found that starts this file: it has no main, is no test, and no application uses its module.");
        } else {
            String[] fields = arguments[3].split("\t", -1);
            config = fields[0].isEmpty() ? configs.smart() : configs.get(fields[0]);
            if (isDebug && fields.length > 1) nonce = fields[1];
            if (config == null) throw new Problem(fields[0].isEmpty() ? "Nothing was found that can be started: no main, no Quarkus and no .war." : "This way to start is not there any more.");
        }
        Files.writeString(Path.of(arguments[1]), new Launch(configs).of(config, nonce));
    }

    private static void choose(Settings settings, Map<String, Object> chosen) throws IOException {
        if (Boolean.TRUE.equals(chosen.get("trusted"))) settings.set("trusted", "yes");
        if (chosen.containsKey("jdk")) settings.set("jdk", (String) chosen.get("jdk"));
        if (chosen.get("config") instanceof String id) {
            for (String field : FIELDS) if (chosen.containsKey(field)) settings.set(field + "." + id, (String) chosen.get(field));
        }
    }

    /** What the panel shows. The options and variables of IntelliJ stay here: there can be passwords in them. */
    private static Map<String, Object> find(Configs configs) throws IOException {
        Settings settings = configs.settings;
        Config smart = configs.smart();
        List<Object> list = new ArrayList<>();
        for (Config config : configs.all) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", config.id());
            item.put("name", config.name);
            item.put("type", config.type.name().toLowerCase());
            item.put("title", Launch.titleOf(config));
            item.put("module", config.module == null ? "" : config.module.name);
            item.put("intellij", config.fromIntelliJ);
            item.put("application", config.isApplication());
            item.put("profile", config.profiles);
            item.put("choices", Configs.profilesOf(config.module));
            List<String> hidden = new ArrayList<>();
            if (!config.vm.isEmpty()) hidden.add("VM options");
            if (!config.arguments.isEmpty()) hidden.add("arguments");
            if (!config.environment.isEmpty()) hidden.add(config.environment.size() + (config.environment.size() == 1 ? " variable" : " variables"));
            item.put("hidden", hidden);
            Map<String, Object> own = new LinkedHashMap<>();
            for (String field : FIELDS) own.put(field, settings.get(field + "." + config.id()));
            item.put("own", own);
            item.put("java", config.module == null ? 0 : config.module.java());
            list.add(item);
        }
        int wanted = smart != null && smart.module != null ? smart.module.java() : configs.project.modules.stream().mapToInt(Project.Module::java).max().orElse(0);
        Jdk jdk = Jdk.choose(settings.get("jdk"), wanted);
        Map<String, Object> found = new LinkedHashMap<>();
        found.put("configs", list);
        found.put("smart", smart == null ? null : smart.id());
        found.put("reason", configs.reason(smart));
        found.put("wanted", wanted);
        found.put("trusted", configs.project.modules.isEmpty() || settings.get("trusted") != null);
        found.put("chosen", settings.get("jdk"));
        found.put("jdk", jdk == null ? null : Map.of("version", jdk.version(), "home", jdk.home()));
        found.put("breakpoints", new Debugger(configs.project, settings).breakpoints().keySet());
        boolean hasWar = configs.all.stream().anyMatch(config -> config.type == Config.Type.TOMCAT);
        found.put("tomcats", hasWar ? Tomcat.all(configs.project.top).stream().map(tomcat -> Map.of("version", tomcat.version(), "home", tomcat.home())).toList() : List.of());
        return found;
    }
}
