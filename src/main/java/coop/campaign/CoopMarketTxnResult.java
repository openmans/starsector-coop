package coop.campaign;

import java.util.List;
import java.util.Objects;

/**
 * R13: the body of a {@code MARKET_TXN_RESULT} — the host's verdict on one guest market
 * transaction, correlated back to the line it answers by {@code txnId}.
 *
 * <p>The wire body is one delimited record,
 * {@code txnId|accepted|appliedQty|remaining|price|reason|detail}, carried inside the flat
 * {@code CoopMessages} envelope as a single string (the envelope parser has no nesting). Fields are
 * {@link CoopDelimited}-escaped, so an {@code itemId} or diagnostic containing {@code |} survives.
 *
 * <p>{@code reason} is {@link CoopMarketSync.Rejection}'s name verbatim, {@code OK} on acceptance,
 * which is what makes the body readable in a log without a second decoder.
 */
public record CoopMarketTxnResult(String txnId, boolean accepted, int appliedQty, int remaining,
                                  float unitPrice, CoopMarketSync.Rejection reason, String detail) {

    public CoopMarketTxnResult {
        txnId = CoopDelimited.normalize(txnId);
        reason = Objects.requireNonNull(reason, "reason");
        if (accepted != (reason == CoopMarketSync.Rejection.OK)) {
            throw new IllegalArgumentException("accepted=" + accepted + " contradicts reason=" + reason);
        }
        detail = CoopDelimited.normalize(detail);
    }

    /** The verdict on {@code txnId} that {@code result} describes. */
    public static CoopMarketTxnResult of(String txnId, CoopMarketSync.TransactionResult result) {
        Objects.requireNonNull(result, "result");
        return new CoopMarketTxnResult(txnId, result.accepted(), result.appliedQty(),
                result.remaining(), result.unitPrice(), result.reason(), result.detail());
    }

    public String encode() {
        return CoopDelimited.field(txnId)
                + "|" + accepted
                + "|" + appliedQty
                + "|" + remaining
                + "|" + Float.toString(unitPrice)
                + "|" + reason.name()
                + "|" + CoopDelimited.field(detail);
    }

    /**
     * @throws IllegalArgumentException on a body that is not exactly seven fields or names a reason
     *                                  this build does not know — a malformed verdict is dropped by
     *                                  the caller, never guessed at.
     */
    public static CoopMarketTxnResult decode(String body) {
        List<String> fields = CoopDelimited.split(body == null ? "" : body);
        if (fields.size() != 7) {
            throw new IllegalArgumentException("Expected 7 MARKET_TXN_RESULT fields, got "
                    + fields.size() + ": " + body);
        }
        return new CoopMarketTxnResult(fields.get(0), Boolean.parseBoolean(fields.get(1).trim()),
                Integer.parseInt(fields.get(2).trim()), Integer.parseInt(fields.get(3).trim()),
                Float.parseFloat(fields.get(4).trim()),
                CoopMarketSync.Rejection.valueOf(fields.get(5).trim()), fields.get(6));
    }

    /** One line, for the log entry every verdict writes. */
    public String describe() {
        return "txn=" + txnId
                + " " + (accepted ? "accepted" : "rejected " + reason)
                + " appliedQty=" + appliedQty
                + " remaining=" + remaining
                + " price=" + unitPrice
                + (detail.isEmpty() ? "" : " (" + detail + ")");
    }
}
