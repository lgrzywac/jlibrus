package io.github.wlk.jlibrus.server.domain.summary;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

/**
 * One run of a frequency's summaries, attempted until it is finished. Once an attempt has delivered, every later
 * attempt has the same window and period key, so subscribers already mailed stay blocked by their claims and the
 * rest get what they got. Before that (the run was postponed) a retry moves the run to the retry instant.
 *
 * @param at        the minute the run fired (or was last moved to); fixes the period key and the "upcoming" days
 * @param since     where its "new" entries start (where the previous run ended)
 * @param attempt   1 for the first attempt; the run stops after {@link #MAX_ATTEMPTS}
 * @param delivered whether an attempt got as far as delivering, which fixes the window
 */
public record SummaryRun(Frequency frequency, Instant at, Instant since, int attempt, boolean delivered) {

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

    /** A run that has not delivered yet. */
    public SummaryRun(Frequency frequency, Instant at, Instant since, int attempt) {
        this(frequency, at, since, attempt, false);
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

    /** The next attempt with the same window. */
    public SummaryRun retried() {
        return new SummaryRun(frequency, at, since, attempt + 1, delivered);
    }

    /**
     * The next attempt, made at {@code now}. A run that has not delivered to anyone (it was postponed while Librus
     * data was incomplete) moves to {@code now}, so it includes what was noticed meanwhile, typically the entries
     * the outage held back; a run that delivered keeps its window. A move that would change the period is not made.
     */
    public SummaryRun retriedAt(Instant now, ZoneId zone) {
        Instant minute = now.truncatedTo(ChronoUnit.MINUTES);
        if (delivered || !minute.isAfter(at)) {
            return retried();
        }
        SummaryRun moved = new SummaryRun(frequency, minute, since, attempt + 1, false);
        return moved.window(zone).periodKey().equals(window(zone).periodKey()) ? moved : retried();
    }

    /** This run once an attempt delivers: from then on its window stays fixed. */
    public SummaryRun delivering() {
        return new SummaryRun(frequency, at, since, attempt, true);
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

    /** The stored form: {@code <at> <since> <attempt> <delivered>}. */
    public String encode() {
        return at + " " + since + " " + attempt + " " + delivered;
    }

    /** Reads a stored run back; a value that is not one reads as none. */
    public static Optional<SummaryRun> decode(Frequency frequency, String stored) {
        String[] parts = stored.strip().split(" ", -1);
        if (parts.length != 4 || !"true".equals(parts[3]) && !"false".equals(parts[3])) {
            return Optional.empty();
        }
        try {
            return Optional.of(new SummaryRun(frequency, Instant.parse(parts[0]), Instant.parse(parts[1]),
                    Integer.parseInt(parts[2]), "true".equals(parts[3])));
        } catch (DateTimeParseException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
