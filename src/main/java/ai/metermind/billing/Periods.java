package ai.metermind.billing;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** UTC calendar months: start inclusive, end exclusive. */
public final class Periods {
    private Periods() {}

    public static LocalDate of(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC).toLocalDate().withDayOfMonth(1);
    }

    public static Instant start(LocalDate period) {
        return period.atStartOfDay().toInstant(ZoneOffset.UTC);
    }

    public static Instant end(LocalDate period) {
        return start(period.plusMonths(1));
    }

    public static OffsetDateTime ts(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
