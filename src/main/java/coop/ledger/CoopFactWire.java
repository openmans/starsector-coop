package coop.ledger;

import java.util.ArrayList;
import java.util.List;

/**
 * The wire codec for one catch-up batch: the facts a returning guest missed, in host order.
 *
 * <p><b>Why a delimited body rather than nested JSON.</b> The coop envelope's payload is a flat
 * object on every other channel, and the mod's older flat parser is still the shape its bodies are
 * written against ({@code MARKET_TXN_RESULT}, {@code RAID_RESULT} and the fleet codecs all carry one
 * opaque string). A batch therefore travels as one string in the message payload, encoded here:
 * one fact per line, six pipe-delimited fields —
 * {@code id|kind|hostSeq|atHostMillis|cellKey|payload} — with the field separators escaped so an id
 * or payload containing one survives the round trip.
 *
 * <p><b>Order is not this codec's job.</b> It writes the list it is given and reads it back in the
 * same order; the order itself is {@link CoopFactCatchUp#plan}'s host order. What the codec does
 * guarantee is that a re-delivered batch decodes to equal facts, which is what makes the receiver's
 * dedupe-by-id a no-op instead of a second apply.
 *
 * <p><b>Cap.</b> {@link #MAX_BATCH} is the most facts one message may carry. It bounds both the
 * encoder (a caller cannot accidentally put a whole journal in one frame) and the decoder (a peer
 * cannot hand the pump a batch larger than the contract). The cap truncates the tail, never the
 * head: the planner's contract is that a batch always starts at the oldest missed fact.
 */
public final class CoopFactWire {

    /** Most facts one {@code LEDGER_CATCHUP} message may carry. */
    public static final int MAX_BATCH = 64;

    private static final char RECORD_SEPARATOR = '\n';
    private static final char FIELD_SEPARATOR = '|';
    private static final int FIELD_COUNT = 6;

    private CoopFactWire() {
    }

    /**
     * Encodes {@code facts} as the delimited batch body.
     *
     * @throws IllegalArgumentException when the batch is larger than {@link #MAX_BATCH}
     */
    public static String encode(List<CoopFact> facts) {
        if (facts == null) {
            throw new IllegalArgumentException("facts are required");
        }
        if (facts.size() > MAX_BATCH) {
            throw new IllegalArgumentException("catch-up batch over cap " + MAX_BATCH + ": "
                    + facts.size());
        }
        StringBuilder out = new StringBuilder(facts.size() * 48);
        for (CoopFact fact : facts) {
            if (out.length() > 0) {
                out.append(RECORD_SEPARATOR);
            }
            out.append(escape(fact.id())).append(FIELD_SEPARATOR)
                    .append(fact.kind().name()).append(FIELD_SEPARATOR)
                    .append(fact.hostSeq()).append(FIELD_SEPARATOR)
                    .append(fact.atHostMillis()).append(FIELD_SEPARATOR)
                    .append(escape(fact.cellKey())).append(FIELD_SEPARATOR)
                    .append(escape(fact.payload()));
        }
        return out.toString();
    }

    /**
     * Decodes a batch body back into facts, preserving the encoded order.
     *
     * @throws IllegalArgumentException on a body this codec did not write: too many facts, a
     *         record with the wrong field count, an unknown kind or a non-numeric sequence
     */
    public static List<CoopFact> decode(String body) {
        if (body == null || body.isEmpty()) {
            return List.of();
        }
        List<CoopFact> facts = new ArrayList<>();
        for (String record : splitRecords(body)) {
            if (record.isEmpty()) {
                continue;
            }
            List<String> fields = splitFields(record);
            if (fields.size() != FIELD_COUNT) {
                throw new IllegalArgumentException("catch-up record has " + fields.size()
                        + " fields, expected " + FIELD_COUNT);
            }
            facts.add(new CoopFact(
                    fields.get(0),
                    CoopFactKind.valueOf(fields.get(1)),
                    parseLong(fields.get(2), "hostSeq"),
                    parseLong(fields.get(3), "atHostMillis"),
                    fields.get(4),
                    fields.get(5)));
            if (facts.size() > MAX_BATCH) {
                throw new IllegalArgumentException("catch-up batch over cap " + MAX_BATCH);
            }
        }
        return List.copyOf(facts);
    }

    private static long parseLong(String text, String field) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("catch-up " + field + " is not a number: " + text, ex);
        }
    }

    private static List<String> splitRecords(String body) {
        List<String> records = new ArrayList<>();
        StringBuilder record = new StringBuilder();
        boolean escaped = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (escaped) {
                record.append('\\').append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == RECORD_SEPARATOR) {
                records.add(record.toString());
                record.setLength(0);
            } else {
                record.append(c);
            }
        }
        if (escaped) {
            // A trailing lone backslash: keep it so splitFields reports the malformed record rather
            // than silently dropping the last byte of a payload.
            record.append('\\');
        }
        records.add(record.toString());
        return records;
    }

    /**
     * Splits one record into fields, reversing {@link #escape}. Backslash sequences are kept intact
     * until the field is done so an escaped separator inside a field cannot split it.
     */
    private static List<String> splitFields(String record) {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean escaped = false;
        for (int i = 0; i < record.length(); i++) {
            char c = record.charAt(i);
            if (escaped) {
                switch (c) {
                    case '\\' -> field.append('\\');
                    case '|' -> field.append('|');
                    case 'n' -> field.append('\n');
                    case 'r' -> field.append('\r');
                    default -> field.append(c);
                }
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == FIELD_SEPARATOR) {
                fields.add(field.toString());
                field.setLength(0);
            } else {
                field.append(c);
            }
        }
        fields.add(field.toString());
        return fields;
    }

    /** Escapes a field so record and field separators survive a round trip. */
    private static String escape(String value) {
        String text = value == null ? "" : value;
        StringBuilder escaped = new StringBuilder(text.length() + 4);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> escaped.append("\\\\");
                case '|' -> escaped.append("\\|");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                default -> escaped.append(c);
            }
        }
        return escaped.toString();
    }
}
