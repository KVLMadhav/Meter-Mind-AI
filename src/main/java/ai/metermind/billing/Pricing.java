package ai.metermind.billing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * Graduated pricing, pure Java. Rates have 6 decimals, line subtotals are exact,
 * and only the final total is rounded (once) to 2 decimals, HALF_UP.
 */
public final class Pricing {
    /** upTo is the last unit (inclusive) of the tier; null means no upper limit. */
    public record Tier(Long upTo, BigDecimal unitPrice) {}
    public record Line(long fromUnit, Long toUnit, long quantity, BigDecimal unitPrice, BigDecimal subtotal) {}
    public record Quote(long quantity, List<Line> lines, BigDecimal total) {}

    /** Unit prices may have up to 6 decimals, for example 0.000125 per token. */
    public static final int RATE_SCALE = 6;
    /** Money is stored and shown with 2 decimals (paise or cents). */
    public static final int MONEY_SCALE = 2;
    public static final RoundingMode ROUNDING = RoundingMode.HALF_UP;

    private Pricing() {}

    public static void validate(List<Tier> tiers) {
        if (tiers == null || tiers.isEmpty() || tiers.getLast().upTo() != null) {
            throw new IllegalArgumentException("The last tier must have no upper limit");
        }
        long previous = 0;
        for (int i = 0; i < tiers.size(); i++) {
            Tier t = tiers.get(i);
            if (t.unitPrice() == null || t.unitPrice().signum() < 0 || t.unitPrice().stripTrailingZeros().scale() > RATE_SCALE
                    || t.unitPrice().compareTo(new BigDecimal("1000000")) > 0) {
                throw new IllegalArgumentException("Unit price must be between 0 and 1000000 with at most 6 decimals");
            }
            if (i < tiers.size() - 1) {
                if (t.upTo() == null || t.upTo() <= previous) {
                    throw new IllegalArgumentException("Tier limits must increase");
                }
                previous = t.upTo();
            }
        }
    }

    public static Quote price(List<Tier> tiers, long quantity) {
        if (quantity < 0) throw new IllegalArgumentException("Quantity cannot be negative");
        validate(tiers);
        var lines = new ArrayList<Line>();
        var total = BigDecimal.ZERO;
        long lower = 0;
        for (Tier tier : tiers) {
            long upper = tier.upTo() == null ? Long.MAX_VALUE : tier.upTo();
            long inTier = Math.max(0, Math.min(quantity, upper) - lower);
            if (inTier > 0) {
                BigDecimal subtotal = tier.unitPrice().multiply(BigDecimal.valueOf(inTier));
                lines.add(new Line(lower + 1, tier.upTo(), inTier, tier.unitPrice(), subtotal));
                total = total.add(subtotal);
            }
            lower = upper;
        }
        return new Quote(quantity, List.copyOf(lines), total.setScale(MONEY_SCALE, ROUNDING));
    }
}
