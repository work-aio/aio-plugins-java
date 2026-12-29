import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** Starts jdb with the breakpoints of the editor. */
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

    /** Where a program that waits for the debugger tells its port. Without a nonce, it is the last one that did. */
    static Path state(Settings settings, String nonce) throws IOException {
        return settings.folder("debug").resolve(nonce.isEmpty() ? "port" : "port-" + Settings.hash(nonce));
    }

    /** What the editor set, by what jdb calls it, such as com.example.Shop:12. The app writes a line and a file in each line. */
    static Set<String> places(Path breakpoints, Consumer<String> report) throws IOException {
        Set<String> found = new LinkedHashSet<>();
        for (String[] fields : read(breakpoints)) {
            Path file = Path.of(fields[1]);
            // Another debugger can be meant.
            if (!file.toString().endsWith(".java") || !Files.exists(file)) continue;
            try {
                found.add(Syntax.stopAt(file, Integer.parseInt(fields[0])));
            } catch (Problem problem) {
                report.accept(file.getFileName() + ": " + problem.getMessage());
            }
        }
        return found;
    }

    private static List<String[]> read(Path breakpoints) throws IOException {
        if (!Files.exists(breakpoints)) return List.of();
        return Files.readAllLines(breakpoints).stream().map(line -> line.split("\t", 2)).filter(fields -> fields.length == 2).toList();
    }

    /** For the panel, such as Shop.java:12. */
    static List<String> shown(Path breakpoints) throws IOException {
        return read(breakpoints).stream().filter(fields -> fields[1].endsWith(".java")).map(fields -> Path.of(fields[1]).getFileName() + ":" + fields[0]).toList();
    }

    /** Waits until the program is ready, then hands the terminal over to jdb. */
    void attach(Path breakpoints, String nonce) throws IOException, InterruptedException {
        System.out.println("Waiting for the program…");
        String port = null;
        Path state = state(settings, nonce);
        for (long second = 0; port == null; second++) {
            if (second > PATIENCE) throw new Problem("The program did not start.");
            List<String> told = Files.exists(state) ? Files.readAllLines(state) : List.of();
            if (told.size() == 2 && (nonce.isEmpty() || told.get(0).equals(nonce)) && isOpen(told.get(1))) port = told.get(1);
            else if (second > START && !isRunning(nonce)) throw new Problem("No program waits for the debugger. Start one with \"Debug\" in the Java tab.");
            else Thread.sleep(1000);
        }
        if (!nonce.isEmpty()) Files.deleteIfExists(state);
        String sources = String.join(":", project.sources(true).stream().map(Path::toString).toList());
        List<String> command = new ArrayList<>(List.of(System.getenv("AIO_HOME") + "/bin/jdb"));
        if (!sources.isEmpty()) command.addAll(List.of("-sourcepath", sources));
        command.addAll(List.of("-connect", "com.sun.jdi.SocketAttach:hostname=127.0.0.1,port=" + port));
        Process jdb = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var input = jdb.getOutputStream();
        String before = textOf(breakpoints);
        Set<String> set = places(breakpoints, System.out::println);
        for (String place : set) input.write(("stop at " + place + "\n").getBytes());
        input.write("run\n".getBytes());
        input.flush();
        Thread follower = new Thread(() -> follow(breakpoints, before, set, input));
        follower.setDaemon(true);
        follower.start();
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

    /** What is set or removed in the editor from now on counts at once. */
    private static void follow(Path breakpoints, String before, Set<String> set, OutputStream input) {
        try {
            while (true) {
                Thread.sleep(500);
                String now = textOf(breakpoints);
                if (now.equals(before)) continue;
                before = now;
                Set<String> next = places(breakpoints, System.out::println);
                StringBuilder commands = new StringBuilder();
                for (String place : set) if (!next.contains(place)) commands.append("clear ").append(place).append('\n');
                for (String place : next) if (!set.contains(place)) commands.append("stop at ").append(place).append('\n');
                set = next;
                // As one piece, so that it does not get into a line from the keyboard.
                input.write(commands.toString().getBytes());
                input.flush();
            }
        } catch (IOException | InterruptedException ended) {
            // jdb is gone.
        }
    }

    private static String textOf(Path breakpoints) throws IOException {
        return Files.exists(breakpoints) ? Files.readString(breakpoints) : "";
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
