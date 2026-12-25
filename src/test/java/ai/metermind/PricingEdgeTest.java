package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;

import ai.metermind.billing.Pricing;
import ai.metermind.billing.Pricing.Tier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Zero, every tier edge, one unit past every edge, very large counts, and rules that hold for any price list. */
class PricingEdgeTest {
    /** 100 free, up to 1,000 at 0.015, up to 50,000 at 0.0125, up to 1,000,000 at 0.009999, then 0.000001. */
    static final List<Tier> FIVE_TIERS = List.of(tier(100L, "0"), tier(1_000L, "0.015"), tier(50_000L, "0.0125"),
            tier(1_000_000L, "0.009999"), tier(null, "0.000001"));

    static Tier tier(Long upTo, String price) { return new Tier(upTo, new BigDecimal(price)); }

    // The expected totals are worked out by hand from the price list above.
    @ParameterizedTest(name = "{0} units cost {1}")
    @CsvSource({
            "0, 0.00",
            "99, 0.00", "100, 0.00", "101, 0.02",                  // 0.015 rounds half up to 0.02
            "999, 13.49", "1000, 13.50", "1001, 13.51",            // 13.485 / 13.500 / 13.5125
            "49999, 625.99", "50000, 626.00", "50001, 626.01",     // 625.9875 / 626.0000 / 626.009999
            "999999, 10125.04", "1000000, 10125.05", "1000001, 10125.05", // 10125.040001 / 10125.05 / 10125.050001
            "1000000000000, 1010124.05"})                          // 10^12 units, the most the quote API accepts
    void everyEdge(long quantity, String total) {
        assertThat(Pricing.price(FIVE_TIERS, quantity).total()).isEqualTo(new BigDecimal(total));
    }

    @Test
    void zeroUnitsHaveNoLines() {
        assertThat(Pricing.price(FIVE_TIERS, 0).lines()).isEmpty();
    }

    @Test
    void theLargestCountsStayExact() {
        // A double keeps about 16 digits. These totals need more.
        assertThat(Pricing.price(List.of(tier(null, "0.07")), Long.MAX_VALUE).total())
                .isEqualTo(new BigDecimal("645636042579834306.49"));
        assertThat(Pricing.price(List.of(tier(1L, "0.01"), tier(null, "1000000")), Long.MAX_VALUE).total())
                .isEqualTo(new BigDecimal("9223372036854775806000000.01"));
    }

    static List<Tier> randomTiers(Random random) {
        var tiers = new ArrayList<Tier>();
        long limit = 0;
        for (int i = random.nextInt(5); i > 0; i--) {
            limit += 1 + random.nextInt(60);
            tiers.add(new Tier(limit, randomPrice(random)));
        }
        tiers.add(new Tier(null, randomPrice(random)));
        return tiers;
    }

    /** Any price the API accepts: 0 to 1,000,000 with up to 6 decimals. */
    static BigDecimal randomPrice(Random random) {
        return new BigDecimal(BigInteger.valueOf(random.nextInt(1_000_001)), random.nextInt(7));
    }

    /** The slow, obvious way: find the price of each unit on its own and add them up. */
    static BigDecimal unitByUnit(List<Tier> tiers, long quantity) {
        var total = BigDecimal.ZERO;
        for (long unit = 1; unit <= quantity; unit++) {
            for (Tier t : tiers) {
                if (t.upTo() == null || unit <= t.upTo()) {
                    total = total.add(t.unitPrice());
                    break;
                }
            }
        }
        return total;
    }

    /** 2,000 random price lists per seed. A failure prints the price list and quantity, so it can be repeated. */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3})
    void rulesThatHoldForAnyPriceList(long seed) {
        var random = new Random(seed);
        for (int i = 0; i < 2_000; i++) {
            var tiers = randomTiers(random);
            long quantity = random.nextInt(400);
            var quote = Pricing.price(tiers, quantity);
            String what = tiers + " x " + quantity;

            var exact = unitByUnit(tiers, quantity);
            assertThat(quote.total()).as(what).isEqualTo(exact.setScale(2, RoundingMode.HALF_UP));
            // Lines are exact: nothing is rounded before the total.
            assertThat(quote.lines().stream().map(Pricing.Line::subtotal).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .as(what).isEqualByComparingTo(exact);
            // Every unit is on exactly one line, and the lines follow each other without a gap.
            long next = 1;
            for (var line : quote.lines()) {
                assertThat(line.fromUnit()).as(what).isEqualTo(next);
                next += line.quantity();
            }
            assertThat(next - 1).as(what).isEqualTo(quantity);
            // One more unit never makes the bill smaller.
            assertThat(Pricing.price(tiers, quantity + 1).total()).as(what).isGreaterThanOrEqualTo(quote.total());
        }
    }
}
