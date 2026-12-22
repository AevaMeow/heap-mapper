package heapmapper;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;

/** Checks a caller-supplied file against the CPG's recorded source digest. */
final class VerifySourceCommand {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    private VerifySourceCommand() {}

    static int run(String[] args) {
        if (args.length != 2) {
            System.err.println("Usage: heap-mapper verify-source <report.json> <source-file>");
            return 2;
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("command", "verify-source");
        result.put("source", args[1]);
        String status;
        try {
            var report = JSON.readTree(Path.of(args[0]).toFile());
            if (report == null || !"analyze-source".equals(report.path("command").asText())
                    || !report.path("source_sha256").isTextual()
                    || !report.path("source_sha256").asText().matches("[0-9a-f]{64}")) {
                throw new IOException("expected an analyze-source report with a SHA-256 digest");
            }
            String expected = report.get("source_sha256").textValue();
            result.put("expected_sha256", expected);
            try {
                Path source = Path.of(args[1]);
                if (Files.notExists(source)) throw new NoSuchFileException(args[1]);
                if (!Files.isRegularFile(source)) throw new IOException("not a regular source file");
                String actual = SourceDigest.sha256(source);
                result.put("actual_sha256", actual);
                status = actual.equals(expected) ? "MATCH" : "MISMATCH";
            } catch (NoSuchFileException missing) {
                status = "SOURCE_MISSING";
            } catch (IOException | InvalidPathException error) {
                status = "SOURCE_ERROR";
                result.put("diagnostic", error.toString());
            }
        } catch (IOException | InvalidPathException error) {
            status = "REPORT_ERROR";
            result.put("diagnostic", error.toString());
        }
        result.put("source_integrity", status);
        try {
            System.out.println(JSON.writeValueAsString(result));
        } catch (IOException error) {
            System.err.println(error.getMessage());
            return 1;
        }
        return status.equals("MATCH") ? 0 : 1;
    }
}
