import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Breakpoints of a project, and jdb, which is started with them. */
final class Debugger {
    private static final long PATIENCE = 15 * 60;
    /** In seconds: until then a program that was started at the same time may not be known yet. */
    private static final long START = 20;

    private final Project project;
    private final Settings settings;

    Debugger(Project project, Settings settings) {
        this.project = project;
        this.settings = settings;
    }

    /** Where a program that waits for the debugger tells its port. */
    static Path state(Settings settings) throws IOException {
        return settings.folder("debug").resolve("port");
    }

    /** By what jdb calls them, such as com.example.Shop:12, with the file. */
    Map<String, String> breakpoints() {
        Map<String, String> found = new LinkedHashMap<>();
        for (String line : Project.first(settings.get("breakpoints")).split("\n")) {
            String[] fields = line.split("\t");
            if (fields.length == 2) found.put(fields[0], fields[1]);
        }
        return found;
    }

    private void save(Map<String, String> breakpoints) throws IOException {
        List<String> lines = new ArrayList<>();
        breakpoints.forEach((place, file) -> lines.add(place + "\t" + file));
        settings.set("breakpoints", String.join("\n", lines));
    }

    void toggle(Path file, int line) throws IOException {
        Map<String, String> all = breakpoints();
        String place = Syntax.stopAt(file, line);
        boolean isNew = all.remove(place) == null;
        if (isNew) all.put(place, project.top.relativize(file).toString());
        save(all);
        System.out.println((isNew ? "Breakpoint set: " : "Breakpoint removed: ") + place);
        System.out.println("It counts from the next time that the debugger is started.");
    }

    void remove(String place) throws IOException {
        Map<String, String> all = breakpoints();
        all.remove(place);
        save(all);
    }

    /** Waits until the program is ready, then hands the terminal over to jdb. */
    void attach(String nonce) throws IOException, InterruptedException {
        System.out.println("Waiting for the program…");
        String port = null;
        for (long second = 0; port == null; second++) {
            if (second > PATIENCE) throw new Problem("The program did not start.");
            List<String> told = Files.exists(state(settings)) ? Files.readAllLines(state(settings)) : List.of();
            if (told.size() == 2 && (nonce.isEmpty() || told.get(0).equals(nonce)) && isOpen(told.get(1))) port = told.get(1);
            else if (second > START && !isRunning(nonce)) throw new Problem("No program waits for the debugger. Start one with \"Debug\" in the Java tab.");
            else Thread.sleep(1000);
        }
        String sources = String.join(":", project.sources(true).stream().map(Path::toString).toList());
        List<String> command = new ArrayList<>(List.of(System.getenv("AIO_HOME") + "/bin/jdb"));
        if (!sources.isEmpty()) command.addAll(List.of("-sourcepath", sources));
        command.addAll(List.of("-connect", "com.sun.jdi.SocketAttach:hostname=127.0.0.1,port=" + port));
        Process jdb = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var input = jdb.getOutputStream();
        for (String place : breakpoints().keySet()) input.write(("stop at " + place + "\n").getBytes());
        input.write("run\n".getBytes());
        input.flush();
        System.out.println("Useful: where, locals, print NAME, step, next, cont, list, stop at CLASS:LINE, quit");
        Thread keyboard = new Thread(() -> {
            byte[] line = new byte[4096];
            try {
                for (int length; (length = System.in.read(line)) >= 0; input.flush()) input.write(line, 0, length);
                input.close();
            } catch (IOException ended) {
                // jdb is gone, and so is this in a moment.
            }
        });
        keyboard.setDaemon(true);
        keyboard.start();
        System.exit(jdb.waitFor());
    }

    /** Whether the program, or any one that is debugged, still runs or is still compiled. */
    private static boolean isRunning(String nonce) throws IOException {
        Process list = new ProcessBuilder("/bin/bash", System.getenv("AIO_PLUGIN") + "/scripts/running.sh").redirectError(ProcessBuilder.Redirect.DISCARD).start();
        return new String(list.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines()
            .map(line -> line.split("\t", -1)).anyMatch(fields -> fields.length == 3 && !fields[2].isEmpty() && (nonce.isEmpty() || fields[2].equals(nonce)));
    }

    /** Connecting to see whether somebody is there would count as the debugger. */
    private static boolean isOpen(String port) throws IOException, InterruptedException {
        return new ProcessBuilder("/usr/sbin/lsof", "-nP", "-iTCP:" + port, "-sTCP:LISTEN").redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0;
    }
}
