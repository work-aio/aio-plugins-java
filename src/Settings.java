import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;

/** What was chosen for a project. It is kept out of the project, so that nobody commits it. */
final class Settings {
    final Path data = Path.of(System.getenv("AIO_DATA"));
    private final Path file;
    private final Properties values = new Properties();

    Settings(Path project) throws IOException {
        file = data.resolve("projects").resolve(hash(project.toString()) + ".properties");
        if (Files.exists(file)) values.load(new StringReader(Files.readString(file)));
    }

    static String hash(String text) {
        try {
            byte[] sum = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(sum, 0, 12);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Null when nothing was chosen, which is not the same as an empty text. */
    String get(String name) {
        return values.getProperty(name);
    }

    void set(String name, String value) throws IOException {
        if (value == null) values.remove(name);
        else values.setProperty(name, value);
        Files.createDirectories(file.getParent());
        Path next = Files.createTempFile(file.getParent(), "new", null);
        try (var out = Files.newBufferedWriter(next)) {
            values.store(out, null);
        }
        Files.move(next, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** A folder for what belongs to this project, such as the base of a Tomcat. */
    Path folder(String name) throws IOException {
        String project = file.getFileName().toString().replace(".properties", "");
        return Files.createDirectories(data.resolve("work").resolve(project).resolve(name));
    }
}
