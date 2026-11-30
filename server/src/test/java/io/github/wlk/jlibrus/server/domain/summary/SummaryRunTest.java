package io.github.wlk.jlibrus.server.domain.summary;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SummaryRunTest {

    private static final ZoneId ZONE = ZoneId.of("Europe/Warsaw");
    private static final ZonedDateTime FIRED = ZonedDateTime.of(2026, 11, 23, 18, 0, 0, 0, ZONE);
    private static final Instant AT = FIRED.toInstant();

    @Test
    void scheduledRunStartsWhereThePreviousRunEnded() {
        Instant previousUntil = AT.minus(3, ChronoUnit.HOURS);

        SummaryRun run = SummaryRun.scheduled(Frequency.DAILY, AT, ZONE, previousUntil);

        assertThat(run.since()).isEqualTo(previousUntil);
        assertThat(run.attempt()).isEqualTo(1);
        assertThat(run.window(ZONE)).isEqualTo(SummaryWindow.of(Frequency.DAILY, FIRED).continuingFrom(previousUntil));
    }

    @Test
    void firstScheduledRunCoversTheWholePeriod() {
        SummaryRun run = SummaryRun.scheduled(Frequency.WEEKLY, AT, ZONE, null);

        assertThat(run.since()).isEqualTo(FIRED.minusWeeks(1).toInstant());
    }

    @Test
    void runIsTimedToTheMinute() {
        SummaryRun run = SummaryRun.scheduled(Frequency.DAILY, AT.plusSeconds(42), ZONE, null);

        assertThat(run.at()).isEqualTo(AT);
    }

    @Test
    void retryKeepsTheWindowOfTheFirstAttemptAfterUntilMovedOn() {
        SummaryRun first = SummaryRun.scheduled(Frequency.DAILY, AT, ZONE, AT.minus(2, ChronoUnit.HOURS));
        SummaryWindow sent = first.window(ZONE);

        SummaryRun retry = first.retried();

        assertThat(retry.attempt()).isEqualTo(2);
        assertThat(retry.window(ZONE)).isEqualTo(sent);
        assertThat(retry.window(ZONE).newSince()).isEqualTo(AT.minus(2, ChronoUnit.HOURS));
    }

    @Test
    void attemptsOfOneRunAreTheSameRun() {
        SummaryRun run = SummaryRun.scheduled(Frequency.DAILY, AT, ZONE, null);

        assertThat(run.retried().isSameRunAs(run)).isTrue();
        assertThat(new SummaryRun(Frequency.WEEKLY, run.at(), run.since(), 1).isSameRunAs(run)).isFalse();
        assertThat(new SummaryRun(Frequency.DAILY, run.at().plusSeconds(60), run.since(), 1).isSameRunAs(run)).isFalse();
        assertThat(new SummaryRun(Frequency.DAILY, run.at(), run.since().plusSeconds(60), 1).isSameRunAs(run)).isFalse();
    }

    @Test
    void scheduledRunGetsAFirstAttemptAndSixRetries() {
        SummaryRun run = SummaryRun.scheduled(Frequency.DAILY, AT, ZONE, null);
        int attempts = 1;
        while (!run.isLastAttempt()) {
            run = run.retried();
            attempts++;
        }

        assertThat(attempts).isEqualTo(SummaryRun.MAX_ATTEMPTS).isEqualTo(7);
    }

    @Test
    void runTriedOnceIsItsOwnLastAttempt() {
        SummaryRun run = SummaryRun.once(Frequency.MONTHLY, AT, ZONE, null);

        assertThat(run.isLastAttempt()).isTrue();
        assertThat(run.window(ZONE)).isEqualTo(SummaryWindow.of(Frequency.MONTHLY, FIRED));
    }

    @Test
    void incompleteDataPostponesEveryAttemptButTheLast() {
        SummaryRun first = SummaryRun.scheduled(Frequency.DAILY, AT, ZONE, null);
        SummaryRun last = SummaryRun.once(Frequency.DAILY, AT, ZONE, null);

        assertThat(first.postponedBy(true)).isTrue();
        assertThat(first.postponedBy(false)).isFalse();
        assertThat(last.postponedBy(true)).isFalse();
    }

    @Test
    void failedDeliveriesAreRetriedUntilTheLastAttempt() {
        SummaryRun first = SummaryRun.scheduled(Frequency.DAILY, AT, ZONE, null);
        SummaryRun last = SummaryRun.once(Frequency.DAILY, AT, ZONE, null);

        assertThat(first.afterDelivery(0)).isEqualTo(SummaryRun.Outcome.DONE);
        assertThat(first.afterDelivery(1)).isEqualTo(SummaryRun.Outcome.RETRY);
        assertThat(last.afterDelivery(0)).isEqualTo(SummaryRun.Outcome.DONE);
        assertThat(last.afterDelivery(2)).isEqualTo(SummaryRun.Outcome.INCOMPLETE);
    }

    @Test
    void attemptThatThrowsIsRetriedUntilTheLastAttemptEvenPastIt() {
        SummaryRun first = SummaryRun.scheduled(Frequency.DAILY, AT, ZONE, null);
        SummaryRun once = SummaryRun.once(Frequency.DAILY, AT, ZONE, null);

        assertThat(first.afterError()).isEqualTo(SummaryRun.Outcome.RETRY);
        assertThat(once.afterError()).isEqualTo(SummaryRun.Outcome.INCOMPLETE);
        assertThat(once.retried().afterError()).isEqualTo(SummaryRun.Outcome.INCOMPLETE);
    }

    @Test
    void storedRunReadsBackUnchanged() {
        SummaryRun run = SummaryRun.scheduled(Frequency.WEEKLY, AT, ZONE, AT.minus(5, ChronoUnit.DAYS)).retried();

        assertThat(SummaryRun.decode(Frequency.WEEKLY, run.encode())).contains(run);
    }

    @Test
    void malformedStoredRunReadsAsNone() {
        assertThat(SummaryRun.decode(Frequency.DAILY, "")).isEmpty();
        assertThat(SummaryRun.decode(Frequency.DAILY, "garbage")).isEmpty();
        assertThat(SummaryRun.decode(Frequency.DAILY, AT + " " + AT)).isEmpty();
        assertThat(SummaryRun.decode(Frequency.DAILY, AT + " " + AT + " x")).isEmpty();
        assertThat(SummaryRun.decode(Frequency.DAILY, AT + " " + AT + " 0")).isEmpty();
        assertThat(SummaryRun.decode(Frequency.DAILY, "yesterday " + AT + " 1")).isEmpty();
    }

    @Test
    void attemptsStartAtOne() {
        assertThatThrownBy(() -> new SummaryRun(Frequency.DAILY, AT, AT, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
