package thesis.webplatform.catalog;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.StringJoiner;
import org.springframework.core.io.ClassPathResource;

/** Vietnamese presentation labels keyed by the exact source taxonomy path. */
public final class CategoryLabels {
    private static final String SEPARATOR = " > ";
    private static final Map<String, String> LABELS = load();

    private CategoryLabels() {}

    public static String displayPath(String sourcePath) {
        if (sourcePath == null) return null;

        var source = new StringJoiner(SEPARATOR);
        var display = new StringJoiner(SEPARATOR);
        for (String segment : sourcePath.split(SEPARATOR, -1)) {
            source.add(segment);
            display.add(LABELS.getOrDefault(source.toString(), segment));
        }
        return display.toString();
    }

    public static String adminPath(String sourcePath) {
        String display = displayPath(sourcePath);
        return sourcePath == null || sourcePath.equals(display) ? sourcePath : display + " (" + sourcePath + ")";
    }

    private static Map<String, String> load() {
        var resource = new ClassPathResource("catalog/category-labels-vi.tsv");
        var labels = new HashMap<String, String>();
        try (var reader = new BufferedReader(new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            int row = 0;
            while ((line = reader.readLine()) != null) {
                row++;
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] fields = line.split("\t", -1);
                if (fields.length != 2 || fields[0].isBlank() || fields[1].isBlank() || fields[1].contains(">")
                        || labels.putIfAbsent(fields[0], fields[1]) != null) {
                    throw new IllegalStateException("Invalid Vietnamese category label at row " + row);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load Vietnamese category labels", e);
        }
        return Map.copyOf(labels);
    }
}
