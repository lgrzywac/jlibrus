package io.github.wlk.jlibrus.server.domain.agenda;

import io.github.wlk.jlibrus.client.LibrusException;
import io.github.wlk.jlibrus.server.domain.agenda.FeedSources.Failed;
import io.github.wlk.jlibrus.server.domain.agenda.FeedSources.Read;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class FeedSourcesTest {

    private static final Read OLA = new Read("1234567u", "Ola", List.of());
    private static final Read JAN = new Read("7654321u", "Janek", List.of());
    private static final Failed ZOSIA_FOR_GOOD = new Failed("1111111u", false, "wrong password");
    private static final Failed JAN_FOR_NOW = new Failed("7654321u", true, "maintenance");

    @Test
    void everyChildReadIsDrawn() {
        assertThat(FeedSources.usable(List.of(OLA, JAN))).contains(List.of(OLA, JAN));
    }

    @Test
    void childFailingForGoodIsLeftOutWhileAnotherIsRead() {
        assertThat(FeedSources.usable(List.of(OLA, ZOSIA_FOR_GOOD))).contains(List.of(OLA));
    }

    @Test
    void temporaryFailureStopsTheWholeFeedSoNoEventsAreDeleted() {
        assertThat(FeedSources.usable(List.of(OLA, JAN_FOR_NOW))).isEmpty();
        assertThat(FeedSources.usable(List.of(JAN_FOR_NOW, ZOSIA_FOR_GOOD))).isEmpty();
    }

    @Test
    void feedWhoseEveryChildFailsForGoodIsNotDrawnEmpty() {
        assertThat(FeedSources.usable(List.of(ZOSIA_FOR_GOOD))).isEmpty();
    }

    @Test
    void onlyRejectedLoginsAndCaptchasLeaveAChildOut() {
        assertThat(FeedSources.failed("x", new LibrusException.InvalidCredentials("wrong")))
                .isEqualTo(new Failed("x", false, "wrong"));
        assertThat(FeedSources.failed("x", new LibrusException.CaptchaRequired("captcha")).temporary()).isFalse();
        assertThat(FeedSources.failed("x", new LibrusException.ModuleUnavailable("403 on Grades")).temporary()).isTrue();
        assertThat(FeedSources.failed("x", new LibrusException.ServiceUnavailable("maintenance")).temporary()).isTrue();
    }

    @Test
    void feedWithoutChildrenIsDrawnEmpty() {
        assertThat(FeedSources.usable(List.of())).contains(List.of());
    }
}
