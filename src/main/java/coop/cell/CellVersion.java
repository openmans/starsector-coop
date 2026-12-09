package coop.cell;

import java.util.Objects;

/**
 * The identity of one accepted write to a cell: who wrote it, at which sequence number, and on top
 * of which earlier version.
 *
 * <p>This is the V4 state layer's version stamp. A write is accepted only when its {@code base} is
 * exactly the cell's current version (see {@link CellStore}), so a writer that missed an accepted
 * update cannot overwrite it: the conflict is rejected instead of merged. {@code base == null} means
 * "there was no earlier version", which is legal for the first write of a cell only.
 *
 * <p>Equality is deep because the base is part of the provenance: two stamps with the same writer and
 * sequence number but grown from different histories are different versions.
 *
 * <p>{@link #toString()} is a canonical, parseable form. The writer id is escaped so the three
 * delimiters stay unambiguous, the sequence number is plain decimal without leading zeros, and a
 * non-null base follows the {@code '@'} recursively:
 *
 * <pre>
 * version := writer '#' seq ( '@' version )?
 * writer  := any character, with '\', '#' and '@' escaped by a preceding '\'
 * seq     := '0' | [1-9][0-9]*
 * </pre>
 *
 * <p>{@link #parse} accepts what {@link #toString()} produces and rejects everything else, so a
 * version can round-trip through a log line or a text field and two different versions can never
 * print the same text. The form carries the whole chain, which is intended: the chain <em>is</em> the
 * provenance being compared.
 */
public record CellVersion(String writerId, long seq, CellVersion base) {

    private static final char WRITER_END = '#';
    private static final char BASE_START = '@';
    private static final char ESCAPE = '\\';

    public CellVersion {
        Objects.requireNonNull(writerId, "writerId");
        if (writerId.isBlank()) {
            throw new IllegalArgumentException("writerId must not be blank");
        }
        if (seq < 0L) {
            throw new IllegalArgumentException("seq must not be negative: " + seq);
        }
    }

    /** Whether this is a first write, i.e. it was made with no earlier version. */
    public boolean isRoot() {
        return base == null;
    }

    /**
     * The canonical text form described in the class comment.
     *
     * @return a non-empty, parseable representation; equal versions always print identically
     */
    @Override
    public String toString() {
        StringBuilder out = new StringBuilder();
        appendCanonicalTo(out);
        return out.toString();
    }

    /**
     * Parse the canonical form produced by {@link #toString()}.
     *
     * @param text the text to parse
     * @return the version it encodes
     * @throws IllegalArgumentException if {@code text} is not exactly a canonical version string
     */
    public static CellVersion parse(String text) {
        Objects.requireNonNull(text, "text");
        Cursor cursor = new Cursor(text);
        CellVersion version = parseAt(cursor);
        if (cursor.hasMore()) {
            throw cursor.malformed("trailing characters");
        }
        return version;
    }

    private void appendCanonicalTo(StringBuilder out) {
        for (int i = 0; i < writerId.length(); i++) {
            char c = writerId.charAt(i);
            if (c == ESCAPE || c == WRITER_END || c == BASE_START) {
                out.append(ESCAPE);
            }
            out.append(c);
        }
        out.append(WRITER_END).append(seq);
        if (base != null) {
            out.append(BASE_START);
            base.appendCanonicalTo(out);
        }
    }

    private static CellVersion parseAt(Cursor cursor) {
        StringBuilder writer = new StringBuilder();
        boolean writerClosed = false;
        while (cursor.hasMore()) {
            char c = cursor.next();
            if (c == ESCAPE) {
                char escaped = cursor.next();
                if (escaped != ESCAPE && escaped != WRITER_END && escaped != BASE_START) {
                    throw cursor.malformed("unknown escape \\" + escaped);
                }
                writer.append(escaped);
            } else if (c == WRITER_END) {
                writerClosed = true;
                break;
            } else if (c == BASE_START) {
                // toString() escapes every '@' in the writer id, so a bare one here is not canonical.
                throw cursor.malformed("unescaped '@' in the writer id");
            } else {
                writer.append(c);
            }
        }
        if (!writerClosed) {
            throw cursor.malformed("expected '#' after the writer id");
        }
        String writerId = writer.toString();
        if (writerId.isBlank()) {
            throw cursor.malformed("blank writer id");
        }
        long seq = cursor.readSeq();
        CellVersion base = null;
        if (cursor.hasMore()) {
            if (cursor.next() != BASE_START) {
                throw cursor.malformed("expected '@' or end of input");
            }
            base = parseAt(cursor);
        }
        return new CellVersion(writerId, seq, base);
    }

    /** A position in the text; the only mutable state in parsing, kept out of the record. */
    private static final class Cursor {

        private final String text;
        private int at;

        Cursor(String text) {
            this.text = text;
        }

        boolean hasMore() {
            return at < text.length();
        }

        char next() {
            if (!hasMore()) {
                throw malformed("unexpected end of input");
            }
            return text.charAt(at++);
        }

        long readSeq() {
            int start = at;
            while (hasMore() && isDigit(text.charAt(at))) {
                at++;
            }
            int digits = at - start;
            if (digits == 0) {
                throw malformed("expected a decimal sequence number after '#'");
            }
            if (digits > 1 && text.charAt(start) == '0') {
                throw malformed("sequence number has a leading zero");
            }
            String value = text.substring(start, at);
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                throw malformed("sequence number does not fit in a long: " + value);
            }
        }

        IllegalArgumentException malformed(String reason) {
            return new IllegalArgumentException(reason + " at index " + at + " of \"" + text + "\"");
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }
}
