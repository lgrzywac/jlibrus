package io.github.wlk.jlibrus.server.domain.summary;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

/**
 * One run of a frequency's summaries, repeated unchanged until it is finished. Every attempt has the same window
 * and period key, so subscribers already mailed stay blocked by their claims and the rest get what they got.
 *
 * @param at      the minute the run fired; fixes the period key and the "upcoming" days
 * @param since   where its "new" entries start (where the previous run ended)
 * @param attempt 1 for the first attempt; the run stops after {@link #MAX_ATTEMPTS}
 */
public record SummaryRun(Frequency frequency, Instant at, Instant since, int attempt) {

    /** A scheduled run is tried once and retried up to six times. */
    public static final int MAX_ATTEMPTS = 7;

    /** What happens to a run after it delivered to every subscriber it could claim. */
    public enum Outcome {
        /** Every claimed subscriber got the summary (or had nothing new). */
        DONE,
        /** Some deliveries failed; the run is attempted again. */
        RETRY,
        /** Some deliveries failed on the last attempt; those subscribers miss this period. */
        INCOMPLETE
    }

    public SummaryRun {
        Objects.requireNonNull(frequency, "frequency");
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(since, "since");
        if (attempt < 1) {
            throw new IllegalArgumentException("Attempts start at 1");
        }
    }

    /** The first attempt of a run fired {@code at}, continuing from {@code previousUntil} (may be {@code null}). */
    public static SummaryRun scheduled(Frequency frequency, Instant at, ZoneId zone, Instant previousUntil) {
        return start(frequency, at, zone, previousUntil, 1);
    }

    /** A run with a single attempt (a manual "send due now"): it sends whatever data is available. */
    public static SummaryRun once(Frequency frequency, Instant at, ZoneId zone, Instant previousUntil) {
        return start(frequency, at, zone, previousUntil, MAX_ATTEMPTS);
    }

    private static SummaryRun start(Frequency frequency, Instant at, ZoneId zone, Instant previousUntil, int attempt) {
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        Instant since = SummaryWindow.of(frequency, minute.atZone(zone)).continuingFrom(previousUntil).newSince();
        return new SummaryRun(frequency, minute, since, attempt);
    }

    public SummaryRun retried() {
        return new SummaryRun(frequency, at, since, attempt + 1);
    }

    /** Whether {@code other} is an attempt of this run (same frequency, instant and window start). */
    public boolean isSameRunAs(SummaryRun other) {
        return frequency == other.frequency && at.equals(other.at) && since.equals(other.since);
    }

    public boolean isLastAttempt() {
        return attempt >= MAX_ATTEMPTS;
    }

    /** The window of every attempt, independent of where later runs moved the recorded end. */
    public SummaryWindow window(ZoneId zone) {
        return SummaryWindow.of(frequency, at.atZone(zone)).continuingFrom(since);
    }

    /** Incomplete Librus data postpones the run, except on its last attempt, which sends what it has. */
    public boolean postponedBy(boolean incompleteData) {
        return incompleteData && !isLastAttempt();
    }

    public Outcome afterDelivery(int failedDeliveries) {
        if (failedDeliveries == 0) {
            return Outcome.DONE;
        }
        return isLastAttempt() ? Outcome.INCOMPLETE : Outcome.RETRY;
    }

    /**
     * What happens to a run after an attempt that threw before it could finish: it is attempted again, unless that
     * was its last attempt (also a single-attempt run, or one stored past its last attempt), which ends it.
     */
    public Outcome afterError() {
        return isLastAttempt() ? Outcome.INCOMPLETE : Outcome.RETRY;
    }

    /** The stored form: {@code <at> <since> <attempt>}. */
    public String encode() {
        return at + " " + since + " " + attempt;
    }

    /** Reads a stored run back; a value that is not one reads as none. */
    public static Optional<SummaryRun> decode(Frequency frequency, String stored) {
        String[] parts = stored.strip().split(" ", -1);
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            return Optional.of(new SummaryRun(frequency, Instant.parse(parts[0]), Instant.parse(parts[1]),
                    Integer.parseInt(parts[2])));
        } catch (DateTimeParseException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
