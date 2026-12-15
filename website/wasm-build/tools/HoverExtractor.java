import com.mezze.language.ast.OperatorMapping;
import com.mezze.language.parser.MezzeParser;
import com.mezze.language.parsedast.ParsedModule;
import com.mezze.language.typechecker.TypeChecker;
import com.mezze.language.typedast.TypedModule;
import com.mezze.language.langservice.hover.HoverInfo;
import com.mezze.language.typechecker.TypeCheckOutputKt;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Precomputes hover types for the landing page's fixed code samples.
 *
 * Same logic as MezzeWeb.typeAt, run on the JVM at build time: the landing page
 * shows four samples that never change, so shipping a small position -> type map
 * gives the same hovers as the tour without the 55MB runtime.
 *
 * Usage: HoverExtractor <sample.mz>... — prints JSON to stdout.
 */
public final class HoverExtractor {

    public static void main(String[] args) throws Exception {
        StringBuilder out = new StringBuilder("{\n");
        for (int f = 0; f < args.length; f++) {
            String source = Files.readString(Path.of(args[f]));
            String name = Path.of(args[f]).getFileName().toString().replaceAll("\\.mz$", "");
            out.append("  ").append(quote(name)).append(": {\n");

            Map<String, String> hovers = extract(source);
            int i = 0;
            for (Map.Entry<String, String> e : hovers.entrySet()) {
                out.append("    ").append(quote(e.getKey())).append(": ")
                   .append(quote(e.getValue()));
                out.append(++i < hovers.size() ? ",\n" : "\n");
            }
            out.append(f + 1 < args.length ? "  },\n" : "  }\n");
        }
        out.append("}\n");
        System.out.print(out);
    }

    /** Every position that resolves to a type, keyed "line:col". */
    private static Map<String, String> extract(String source) {
        Map<String, String> hovers = new LinkedHashMap<>();
        Checked ck = typecheck(source);
        if (ck == null) return hovers;

        String[] lines = source.split("\n", -1);
        for (int line = 1; line <= lines.length; line++) {
            String text = lines[line - 1];
            for (Span span : identifiers(text)) {
                // Probe the middle of the token: findAtPosition wants a
                // position inside the span, and edges are ambiguous.
                int col = span.start + 1 + (span.length() / 2);
                String type = typeAt(ck, line, col);
                if (type.isEmpty()) continue;
                // Record the whole span so hovering anywhere in the word works.
                for (int c = span.start + 1; c <= span.end; c++) {
                    hovers.put(line + ":" + c, type);
                }
            }
        }
        return hovers;
    }

    /** Everything HoverInfo needs about a checked sample. */
    private record Checked(
        String source,
        ParsedModule parsed,
        TypedModule typedModule,
        HoverInfo.Context ctx) {}

    private static Checked typecheck(String source) {
        try {
            ParsedModule m = new MezzeParser().parseParsedModule(source, "/tmp/sample.mz");
            TypeChecker tc = new TypeChecker();
            TypeChecker.TypeCheckResult r = tc.checkParsedModule(m, Path.of("/tmp"), null, true);
            if (!(r instanceof TypeChecker.TypeCheckResult.Success s)) return null;
            com.mezze.language.typechecker.TypeCheckResult hr =
                TypeCheckOutputKt.toHoverResult(r);
            HoverInfo.Context ctx = new HoverInfo.Context(
                source, hr, tc.getTypeAliases(), m, hr,
                null, null, null, null);
            return new Checked(source, m, s.getTypedModule(), ctx);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Hover markdown for a position, from the shared HoverInfo.
     *
     * The same renderer the LSP and the playground use, so a static sample on
     * the landing page and the same code in the tour agree — this used to be a
     * third, weaker copy that printed a bare type with no alias resolution
     * (a declared `Money` showed up as `'a`).
     *
     * HoverInfo is 0-based, matching the LSP's Position; callers here use the
     * 1-based Loc convention.
     */
    private static String typeAt(Checked ck, int line, int col) {
        try {
            // HoverInfo searches impl bodies too, and shows only the token's own
            // information: the innermost expression around a position is not it.
            String md = HoverInfo.INSTANCE.at(ck.ctx, line - 1, col - 1);
            return md == null ? "" : md;
        } catch (Throwable t) {
            return "";
        }
    }

    private record Span(int start, int end) {
        int length() { return end - start; }
    }

    /**
     * Word spans in the code, skipping comments and literal string text.
     *
     * Interpolations are code, not text: everything inside $(...) is scanned,
     * because those expressions are typechecked like any other and deserve a
     * hover. Only the literal characters around them are skipped.
     */
    private static List<Span> identifiers(String text) {
        List<Span> spans = new ArrayList<>();
        int hash = commentStart(text);
        String scan = hash >= 0 ? text.substring(0, hash) : text;

        int i = 0;
        boolean inString = false;
        int interpDepth = 0;
        while (i < scan.length()) {
            char c = scan.charAt(i);

            if (c == '"' && interpDepth == 0) {
                inString = !inString;
                i++;
                continue;
            }
            if (inString && interpDepth == 0
                && c == '$' && i + 1 < scan.length() && scan.charAt(i + 1) == '(') {
                interpDepth = 1;
                i += 2;
                continue;
            }
            if (interpDepth > 0) {
                if (c == '(') interpDepth++;
                else if (c == ')') { interpDepth--; i++; continue; }
            }
            // Inside a string but outside an interpolation: literal text.
            if (inString && interpDepth == 0) { i++; continue; }

            // An operator is a token with a hover of its own: the ability operation it calls.
            if (OPERATOR_CHARS.indexOf(c) >= 0) {
                int start = i;
                while (i < scan.length() && OPERATOR_CHARS.indexOf(scan.charAt(i)) >= 0) i++;
                if (OperatorMapping.INSTANCE.getBINARY_OPERATORS().containsKey(scan.substring(start, i))) spans.add(new Span(start, i));
                continue;
            }
            if (!(Character.isLetter(c) || c == '_')) { i++; continue; }
            int start = i;
            while (i < scan.length()
                   && (Character.isLetterOrDigit(scan.charAt(i)) || scan.charAt(i) == '_')) i++;
            spans.add(new Span(start, i));
        }
        return spans;
    }

    private static final String OPERATOR_CHARS = "+-*/%=!<>&|";

    /** Index of a line comment, ignoring any # that sits inside a string. */
    private static int commentStart(String text) {
        boolean inString = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') inString = !inString;
            else if (c == '#' && !inString) return i;
        }
        return -1;
    }

    private static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"'  -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\t' -> b.append("\\t");
                default   -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }
}
