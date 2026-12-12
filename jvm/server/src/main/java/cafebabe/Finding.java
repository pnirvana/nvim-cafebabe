package cafebabe;

import cafebabe.Text.Span;

import java.util.*;

/** A result of an inspection. The id is the one IntelliJ uses, so existing suppressions keep working. */
public record Finding(Span span, String id, int severity, String message, List<Fix> fixes) {
    public record Edit(int start, int end, String text) { }
    /** imports are canonical names the edits rely on. */
    public record Fix(String title, List<Edit> edits, List<String> imports) {
        public Fix(String title, Edit... edits) { this(title, List.of(edits), List.of()); }
    }

    public static final int ERROR = 1, WARNING = 2, INFO = 3, HINT = 4;

    public Finding(Span span, String id, int severity, String message, Fix... fixes) { this(span, id, severity, message, Arrays.asList(fixes)); }
}
