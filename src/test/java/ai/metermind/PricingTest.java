package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.metermind.billing.Pricing;
import ai.metermind.billing.Pricing.Tier;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PricingTest {
    static final List<Tier> TIERS = List.of(new Tier(1000L, BigDecimal.ZERO),
            new Tier(10000L, new BigDecimal("0.10")), new Tier(null, new BigDecimal("0.07")));

    @ParameterizedTest
    @CsvSource({"0,0.00", "1,0.00", "1000,0.00", "1001,0.10", "10000,900.00", "10001,900.07", "12000,1040.00",
            "1000000000,70000200.00"})
    void boundaries(long quantity, String total) {
        assertThat(Pricing.price(TIERS, quantity).total()).isEqualByComparingTo(total);
    }

    @Test
    void showsEachTier() {
        var lines = Pricing.price(TIERS, 12000).lines();
        assertThat(lines).extracting(Pricing.Line::quantity).containsExactly(1000L, 9000L, 2000L);
        assertThat(lines.get(1).subtotal()).isEqualByComparingTo("900");
        assertThat(lines.get(2).subtotal()).isEqualByComparingTo("140");
    }

    @Test
    void roundsOnlyTheTotalHalfUp() {
        var tiers = List.of(new Tier(1L, new BigDecimal("0.005")), new Tier(null, new BigDecimal("0.004")));
        assertThat(Pricing.price(tiers, 2).total()).isEqualByComparingTo("0.01");
    }

    @Test
    void rejectsBadInput() {
        assertThatThrownBy(() -> Pricing.price(TIERS, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Pricing.validate(List.of(new Tier(5L, BigDecimal.ONE))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
