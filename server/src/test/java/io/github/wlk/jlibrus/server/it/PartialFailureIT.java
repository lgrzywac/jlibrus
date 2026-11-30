package io.github.wlk.jlibrus.server.it;

import io.github.wlk.jlibrus.server.config.AppContext;
import io.github.wlk.jlibrus.server.domain.EntryType;
import io.github.wlk.jlibrus.server.domain.TimelineEntry;
import io.github.wlk.jlibrus.server.domain.summary.Frequency;
import io.github.wlk.jlibrus.server.domain.summary.SummaryRun;
import io.github.wlk.jlibrus.server.librus.LibrusData;
import io.github.wlk.jlibrus.server.persistence.DispatchRepository;
import io.github.wlk.jlibrus.server.persistence.Jdbc;
import io.github.wlk.jlibrus.server.persistence.SettingRepository;
import io.github.wlk.jlibrus.server.persistence.SubscriptionRepository;
import io.github.wlk.jlibrus.server.persistence.TimelineRepository;
import io.github.wlk.jlibrus.server.service.ChildService;
import io.github.wlk.jlibrus.server.service.SummaryService;
import io.github.wlk.jlibrus.server.service.SyncService;
import io.quarkus.mailer.Mail;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * One part failing must not take the rest down: a child whose Librus login no longer works, or one subscriber whose
 * mail server refuses a summary. Runs in its own application so the failing account's login backoff stays here.
 * Each summary test uses its own frequency, because where the last run ended is kept per frequency.
 */
@QuarkusTest
@QuarkusTestResource(MockLibrusResource.class)
@TestProfile(PartialFailureIT.Profile.class)
class PartialFailureIT {

    /** A third child whose configured password is no longer valid, and a mail server that can refuse recipients. */
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("LIBRUS_ACCOUNT_3_LOGIN", "1111111u",
                    "LIBRUS_ACCOUNT_3_PASSWORD", "stale",
                    "LIBRUS_ACCOUNT_3_NAME", "Zosia");
        }

        @Override
        public Set<Class<?>> getEnabledAlternatives() {
            return Set.of(FlakyMailer.class);
        }
    }

    @Inject
    SummaryService summaries;

    @Inject
    FlakyMailer mailer;

    @Inject
    TimelineRepository timeline;

    @Inject
    SubscriptionRepository subscriptionRepository;

    @Inject
    DispatchRepository dispatches;

    @Inject
    SettingRepository settings;

    @Inject
    ChildService childService;

    @Inject
    SyncService sync;

    @Inject
    AppContext context;

    @Inject
    LibrusData data;

    @Inject
    Jdbc jdbc;

    private String cookie;

    @BeforeEach
    void setUp() {
        cookie = Session.login();
    }

    @Test
    void childWithFailingLoginDoesNotHideTheOtherChildren() {
        Session.as(cookie).get("/api/children").then().statusCode(200)
                .body("id", contains("1234567u", "7654321u", "1111111u"))
                .body("[0].className", notNullValue())
                .body("[2].name", equalTo("Zosia"))
                .body("[2].className", nullValue());
    }

    @Test
    void calendarOfAllChildrenStaysCurrentWhileOneAccountIsBroken() {
        String path = Session.as(cookie).get("/api/feeds").then().statusCode(200).extract().path("[0].path");

        RestAssured.get(path).then().statusCode(200)
                .body(containsString("BEGIN:VEVENT"))
                .body(not(containsString("Zosia:")));
    }

    @Test
    void calendarOfOnlyBrokenChildrenIsNeverServedEmpty() {
        String path = Session.as(cookie).contentType("application/json")
                .body(Map.of("name", "Tylko Zosia", "types", List.of("EVENT", "HOMEWORK"), "childIds", List.of("1111111u")))
                .post("/api/feeds").then().statusCode(200).extract().path("path");

        RestAssured.get(path).then().statusCode(503).header("Retry-After", equalTo("300"))
                .body("message", equalTo("Calendar temporarily unavailable"))
                .body(not(containsString("1111111u")));
    }

    @Test
    void attemptThatThrowsNeitherBlocksOtherFrequenciesNorRetriesForever() {
        BreakableTimeline broken = new BreakableTimeline(jdbc);
        SummaryService service = new SummaryService(subscriptionRepository, dispatches, broken, settings,
                childService, sync, mailer, context);
        subscribe("loop-weekly@example.pl", "weekly");
        mailer.refuse("loop-weekly@example.pl");
        service.sendDue(Frequency.WEEKLY, Instant.now(), false);
        broken.broken = true;
        try {
            assertThatThrownBy(() -> service.sendDue(Frequency.DAILY, Instant.now(), false))
                    .isInstanceOf(IllegalStateException.class);
            mailer.accept("loop-weekly@example.pl");

            service.retryPending();
            assertThat(mailer.sentTo("loop-weekly@example.pl")).hasSize(1);

            for (int retry = 2; retry < SummaryRun.MAX_ATTEMPTS; retry++) {
                service.retryPending();
            }
            assertThat(settings.get("summary.daily.run")).isEmpty();

            assertThatThrownBy(() -> service.sendDue(Frequency.DAILY)).isInstanceOf(IllegalStateException.class);
            assertThat(settings.get("summary.daily.run")).isEmpty();
        } finally {
            broken.broken = false;
        }
    }

    /** Timeline whose summary query fails while {@link #broken}, like a database that refuses reads. */
    static final class BreakableTimeline extends TimelineRepository {
        volatile boolean broken;

        BreakableTimeline(Jdbc jdbc) {
            super(jdbc);
        }

        @Override
        public List<TimelineEntry> findNoticed(Instant from, Instant to) {
            if (broken) {
                throw new IllegalStateException("database refused the read");
            }
            return super.findNoticed(from, to);
        }
    }

    @Test
    void refusedSummaryIsRetriedWithTheSameContentWithoutRepeatingTheOthers() {
        subscribe("retry-ok@example.pl", "weekly");
        subscribe("retry-refused@example.pl", "weekly");
        mailer.refuse("retry-refused@example.pl");

        assertThat(summaries.sendDue(Frequency.WEEKLY, Instant.now(), false)).isEqualTo(1);
        assertThat(mailer.sentTo("retry-refused@example.pl")).isEmpty();

        mailer.accept("retry-refused@example.pl");
        librusOutage(true);
        try {
            summaries.retryPending();
            assertThat(mailer.sentTo("retry-refused@example.pl")).hasSize(1);
        } finally {
            librusOutage(false);
        }
        summaries.retryPending();

        List<Mail> delivered = mailer.sentTo("retry-ok@example.pl");
        List<Mail> retried = mailer.sentTo("retry-refused@example.pl");
        assertThat(delivered).hasSize(1);
        assertThat(retried).hasSize(1);
        assertThat(retried.getFirst().getHtml()).isEqualTo(delivered.getFirst().getHtml());
    }

    @Test
    void nextRunAfterARefusedOneStartsWhereThatOneEnded() {
        subscribe("daily-ok@example.pl", "daily");
        subscribe("daily-refused@example.pl", "daily");
        Instant first = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES);
        summaries.sendDue(Frequency.DAILY, first, false);

        notice("Daily one", first.plus(1, ChronoUnit.HOURS));
        mailer.refuse("daily-refused@example.pl");
        summaries.sendDue(Frequency.DAILY, first.plus(1, ChronoUnit.DAYS), false);
        notice("Daily two", first.plus(25, ChronoUnit.HOURS));
        mailer.accept("daily-refused@example.pl");
        summaries.sendDue(Frequency.DAILY, first.plus(2, ChronoUnit.DAYS), false);
        summaries.retryPending();

        assertThat(mentions("daily-ok@example.pl", "Daily one")).isEqualTo(1);
        assertThat(mentions("daily-ok@example.pl", "Daily two")).isEqualTo(1);
        assertThat(mentions("daily-refused@example.pl", "Daily two")).isEqualTo(1);
    }

    @Test
    void postponedRunPicksUpWhatTheOutageHeldBack() {
        subscribe("postponed@example.pl", "daily");
        settings.remove("summary.daily.until");
        Instant firedAt = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(1, ChronoUnit.MINUTES);
        librusOutage(true);
        try {
            assertThat(summaries.sendDue(Frequency.DAILY, firedAt, false)).isZero();
        } finally {
            librusOutage(false);
        }
        notice("Held back by the outage", firedAt.plusSeconds(30));

        summaries.retryPending();

        assertThat(mentions("postponed@example.pl", "Held back by the outage")).isEqualTo(1);
    }

    @Test
    void pendingRunSurvivesARestartAndStopsAfterItsLastAttempt() {
        subscribe("monthly-refused@example.pl", "monthly");
        notice("Monthly one", Instant.now().minus(1, ChronoUnit.HOURS));
        mailer.refuse("monthly-refused@example.pl");
        summaries.sendDue(Frequency.MONTHLY, Instant.now(), false);

        SummaryService restarted = new SummaryService(subscriptionRepository, dispatches, timeline, settings,
                childService, sync, mailer, context);
        for (int retry = 1; retry < SummaryRun.MAX_ATTEMPTS; retry++) {
            restarted.retryPending();
        }
        mailer.accept("monthly-refused@example.pl");
        restarted.retryPending();

        assertThat(mailer.refusals("monthly-refused@example.pl")).isEqualTo(SummaryRun.MAX_ATTEMPTS);
        assertThat(mailer.sentTo("monthly-refused@example.pl")).isEmpty();
    }

    private void subscribe(String email, String frequency) {
        Session.as(cookie).contentType("application/json")
                .body(Map.of("email", email, "frequencies", List.of(frequency),
                        "types", List.of("GRADE", "EVENT", "HOMEWORK", "LESSON", "TIMETABLE_CHANGE"), "childIds", List.of()))
                .post("/api/subscriptions").then().statusCode(200);
    }

    private void notice(String title, Instant noticedAt) {
        timeline.insertNew(List.of(new TimelineEntry("1234567u", "GRADE:it-" + title, EntryType.GRADE, title,
                null, null, null, null, null, noticedAt)));
    }

    private long mentions(String address, String title) {
        return mailer.sentTo(address).stream().filter(mail -> mail.getHtml().contains(title)).count();
    }

    private void librusOutage(boolean down) {
        MockLibrusResource.mock().state().setOutage(down);
        if (down) {
            MockLibrusResource.mock().state().expireSynergiaSessions();
            data.forgetEverything();
        }
    }
}
