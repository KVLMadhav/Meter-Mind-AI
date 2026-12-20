package ai.metermind;

import static org.assertj.core.api.Assertions.assertThat;

import ai.metermind.billing.Periods;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** Billing periods are UTC calendar months: the start belongs to the period, the end belongs to the next one. */
class PeriodsTest {
    @Test
    void eventAtTheStartBelongsToThePeriod() {
        assertThat(Periods.of(Instant.parse("2026-11-01T00:00:00Z"))).isEqualTo(LocalDate.of(2026, 11, 1));
    }

    @Test
    void eventJustBeforeTheEndStillBelongsToThePeriod() {
        assertThat(Periods.of(Instant.parse("2026-11-30T23:59:59.999999Z"))).isEqualTo(LocalDate.of(2026, 11, 1));
    }

    @Test
    void eventExactlyAtTheEndBelongsToTheNextPeriod() {
        Instant end = Periods.end(LocalDate.of(2026, 11, 1));
        assertThat(end).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
        assertThat(Periods.of(end)).isEqualTo(LocalDate.of(2026, 12, 1));
    }

    @Test
    void periodsUseUtcNotIndiaTime() {
        // 1 Dec 03:00 in India (UTC+05:30) is still 30 Nov in UTC, so it is November usage.
        Instant indiaMorning = Instant.parse("2026-11-30T21:30:00Z");
        assertThat(Periods.of(indiaMorning)).isEqualTo(LocalDate.of(2026, 11, 1));
    }
}
