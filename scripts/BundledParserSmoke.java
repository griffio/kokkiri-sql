import io.pgdescribe.core.SqlParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ServiceLoader;
import java.util.regex.Pattern;

class BundledParserSmoke {
    public static void main(String[] args) throws Exception {
        Path library = Path.of(args[0], System.mapLibraryName("pg_query"));
        if (!Files.isRegularFile(library)) {
            throw new AssertionError("Missing bundled library " + library);
        }
        if (System.getenv("PGD_LIBPG_QUERY") != null || System.getProperty("pgd.libpgquery.path") != null) {
            throw new AssertionError("Run without a libpg_query path override");
        }

        // A missing bundled lookup must fail here even on a host with a system library.
        Path fallback = Files.createTempDirectory("pgd-smoke");
        Path invalidLibrary = fallback.resolve(library.getFileName());
        try {
            Files.createFile(invalidLibrary);
            System.setProperty("java.library.path", fallback.toString());

            var parser = ServiceLoader.load(SqlParser.class).findFirst().orElseThrow();
            String tree = parser.parseTreeJson("SELECT $1::integer");
            var version = Pattern.compile("\"version\"\\s*:\\s*" + Pattern.quote(args[1]) + "\\b");
            if (tree == null || !tree.contains("\"ParamRef\"") || !version.matcher(tree).find()) {
                throw new AssertionError("Unexpected parse tree " + tree);
            }
            if (parser.parseTreeJson("SELECT (") != null) {
                throw new AssertionError("Expected a parse error for invalid SQL");
            }
        } finally {
            Files.deleteIfExists(invalidLibrary);
            Files.delete(fallback);
        }
    }
}
