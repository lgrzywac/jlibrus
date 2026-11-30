package io.github.wlk.jlibrus.server.service;

import io.github.wlk.jlibrus.server.config.AppContext;
import io.github.wlk.jlibrus.server.domain.student.Directory;
import io.github.wlk.jlibrus.server.librus.Children;
import io.github.wlk.jlibrus.server.librus.LibrusData;
import io.github.wlk.jlibrus.server.librus.LibrusSettings;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ChildServiceTest {

    private final Children children = new Children(new SmallRyeConfigBuilder()
            .withSources(new PropertiesConfigSource(Map.of(
                    "LIBRUS_ACCOUNT_1_LOGIN", "1111111u", "LIBRUS_ACCOUNT_1_PASSWORD", "secret",
                    "LIBRUS_ACCOUNT_1_NAME", "Ala",
                    "LIBRUS_ACCOUNT_2_LOGIN", "2222222u", "LIBRUS_ACCOUNT_2_PASSWORD", "secret"), "test", 100))
            .build(), new OfflineSettings());

    @Test
    void childWhoseDetailsCannotBeBuiltIsStillListed() {
        LibrusData unreadable = new LibrusData(children, null) {
            @Override
            public Directory directory(String childId) {
                throw new IllegalStateException("Duplicate subject id in " + childId);
            }
        };
        ChildService service = new ChildService(children, unreadable, null,
                new AppContext(Clock.systemUTC(), ZoneId.of("Europe/Warsaw"), Locale.ROOT, null));

        assertThat(service.list()).containsExactly(
                new ChildService.ChildView("1111111u", "Ala", null, null),
                new ChildService.ChildView("2222222u", "2222222u", null, null));
    }

    /** Settings of accounts that are never contacted. */
    private static final class OfflineSettings implements LibrusSettings {
        @Override
        public Optional<String> endpointOverride() {
            return Optional.of("http://127.0.0.1:9");
        }

        @Override
        public Optional<String> userAgent() {
            return Optional.empty();
        }

        @Override
        public Duration requestTimeout() {
            return Duration.ofSeconds(1);
        }

        @Override
        public String timezone() {
            return "Europe/Warsaw";
        }

        @Override
        public double gradePlus() {
            return 0.5;
        }

        @Override
        public double gradeMinus() {
            return 0.25;
        }
    }
}
