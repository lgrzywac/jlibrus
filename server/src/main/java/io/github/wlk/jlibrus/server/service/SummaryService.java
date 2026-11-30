package io.github.wlk.jlibrus.server.service;

import io.github.wlk.jlibrus.client.LibrusException;
import io.github.wlk.jlibrus.server.config.AppContext;
import io.github.wlk.jlibrus.server.domain.Subscription;
import io.github.wlk.jlibrus.server.domain.TimelineEntry;
import io.github.wlk.jlibrus.server.domain.agenda.AgendaItem;
import io.github.wlk.jlibrus.server.domain.summary.Frequency;
import io.github.wlk.jlibrus.server.domain.summary.Summary;
import io.github.wlk.jlibrus.server.domain.summary.SummaryBuilder;
import io.github.wlk.jlibrus.server.domain.summary.SummaryRenderer;
import io.github.wlk.jlibrus.server.domain.summary.SummaryRun;
import io.github.wlk.jlibrus.server.domain.summary.SummaryWindow;
import io.github.wlk.jlibrus.server.persistence.DispatchRepository;
import io.github.wlk.jlibrus.server.persistence.SettingRepository;
import io.github.wlk.jlibrus.server.persistence.SubscriptionRepository;
import io.github.wlk.jlibrus.server.persistence.TimelineRepository;
import io.quarkus.mailer.Mail;
import io.quarkus.mailer.Mailer;
import io.quarkus.scheduler.Scheduled;
import io.quarkus.scheduler.ScheduledExecution;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Builds and mails daily/weekly/monthly summaries.
 * <ul>
 *   <li>Each (subscription, frequency, period) is claimed in the database before sending, so a repeated tick or a
 *   restart never mails twice; a failed send releases the claim.</li>
 *   <li>A run is stored before it sends anything, and a run that is not finished is attempted again every
 *   {@code summary.retry-interval} (see {@link SummaryRun}), also after a restart: while Librus data is incomplete
 *   it sends nothing and each retry moves it to the retry instant within its period, so it includes what the
 *   outage held back; once it delivered, its window is fixed and only subscribers whose delivery failed are
 *   mailed, with the data the others got. After {@link SummaryRun#MAX_ATTEMPTS} it sends what it has and
 *   stops.</li>
 *   <li>"New" starts where the previous run of the same frequency ended. That end moves as soon as a run sends,
 *   so the next run never repeats its entries, even when it starts before a retry finished.</li>
 * </ul>
 */
@ApplicationScoped
public class SummaryService {

    private static final Logger LOG = Logger.getLogger(SummaryService.class);

    private final SubscriptionRepository subscriptions;
    private final DispatchRepository dispatches;
    private final TimelineRepository timeline;
    private final SettingRepository settings;
    private final ChildService childService;
    private final SyncService sync;
    private final Mailer mailer;
    private final AppContext context;
    /** Data a run sent with, kept for its retries; read and written only under this object's lock. */
    private final Map<Frequency, Gathered> sentWith = new EnumMap<>(Frequency.class);

    private enum Delivery { SENT, NOTHING_NEW, FAILED }

    private record Deliveries(int sent, int failed) {
    }

    private record Gathered(SummaryRun run, Context data) {
    }

    @Inject
    public SummaryService(SubscriptionRepository subscriptions, DispatchRepository dispatches, TimelineRepository timeline,
                          SettingRepository settings, ChildService childService, SyncService sync, Mailer mailer,
                          AppContext context) {
        this.subscriptions = subscriptions;
        this.dispatches = dispatches;
        this.timeline = timeline;
        this.settings = settings;
        this.childService = childService;
        this.sync = sync;
        this.mailer = mailer;
        this.context = context;
    }

    @Scheduled(cron = "${summary.daily-cron:0 0 18 * * ?}", timeZone = "${librus.timezone:Europe/Warsaw}")
    void daily(ScheduledExecution execution) {
        sendDue(Frequency.DAILY, execution.getScheduledFireTime(), false);
    }

    @Scheduled(cron = "${summary.weekly-cron:0 0 18 ? * SUN}", timeZone = "${librus.timezone:Europe/Warsaw}")
    void weekly(ScheduledExecution execution) {
        sendDue(Frequency.WEEKLY, execution.getScheduledFireTime(), false);
    }

    @Scheduled(cron = "${summary.monthly-cron:0 0 18 L * ?}", timeZone = "${librus.timezone:Europe/Warsaw}")
    void monthly(ScheduledExecution execution) {
        sendDue(Frequency.MONTHLY, execution.getScheduledFireTime(), false);
    }

    /** Attempts every stored, unfinished run once more; one frequency failing does not hold up the others. */
    @Scheduled(every = "${summary.retry-interval:30m}", delayed = "5m",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void retryPending() {
        for (Frequency frequency : Frequency.values()) {
            try {
                retry(frequency);
            } catch (RuntimeException e) {
                LOG.errorf(e, "%s summary retry failed", frequency);
            }
        }
    }

    private synchronized void retry(Frequency frequency) {
        pending(frequency).map(run -> run.retriedAt(context.clock().instant(), context.zone()))
                .ifPresent(this::attempt);
    }

    /** Sends the summary of {@code frequency} now, in a single attempt; returns how many were mailed. */
    public int sendDue(Frequency frequency) {
        return sendDue(frequency, context.clock().instant(), true);
    }

    /**
     * Starts the run of {@code frequency} fired {@code at}, replacing an unfinished earlier one. With
     * {@code singleAttempt} (a manual run) it sends whatever data is available and is not retried.
     */
    public synchronized int sendDue(Frequency frequency, Instant at, boolean singleAttempt) {
        pending(frequency).ifPresent(this::logSuperseded);
        Instant until = until(frequency).orElse(null);
        return attempt(singleAttempt
                ? SummaryRun.once(frequency, at, context.zone(), until)
                : SummaryRun.scheduled(frequency, at, context.zone(), until));
    }

    /** Stores the run, then attempts it; a last attempt that throws ends the run instead of leaving it stored. */
    private int attempt(SummaryRun run) {
        settings.put(runKey(run.frequency()), run.encode());
        try {
            return attemptStored(run);
        } catch (RuntimeException e) {
            if (run.afterError() == SummaryRun.Outcome.INCOMPLETE) {
                LOG.errorf("%s summaries for %s: attempt %d failed (%s); giving up, this period is not mailed",
                        run.frequency(), run.window(context.zone()).periodKey(), run.attempt(), e.getMessage());
                forget(run.frequency());
            }
            throw e;
        }
    }

    private int attemptStored(SummaryRun run) {
        SummaryWindow window = run.window(context.zone());
        Context data = dataFor(run, window);
        if (run.postponedBy(data.degraded())) {
            LOG.warnf("%s summaries for %s postponed: Librus data incomplete, will retry", run.frequency(),
                    window.periodKey());
            return 0;
        }
        SummaryRun delivering = run.delivering();
        settings.put(runKey(run.frequency()), delivering.encode());
        settings.put(untilKey(run.frequency()), window.advance(until(run.frequency()).orElse(null)).toString());
        Deliveries deliveries = deliverDue(run.frequency(), window, data);
        finish(delivering, window, data, deliveries);
        return deliveries.sent();
    }

    private void finish(SummaryRun run, SummaryWindow window, Context data, Deliveries deliveries) {
        Frequency frequency = run.frequency();
        switch (run.afterDelivery(deliveries.failed())) {
            case RETRY -> {
                sentWith.put(frequency, new Gathered(run, data));
                LOG.warnf("%s summaries for %s: %d sent, %d failed (attempt %d); will retry", frequency,
                        window.periodKey(), deliveries.sent(), deliveries.failed(), run.attempt());
                return;
            }
            case INCOMPLETE -> LOG.errorf("%s summaries for %s: %d sent, %d failed on the last attempt; "
                    + "those subscribers miss this period", frequency, window.periodKey(), deliveries.sent(),
                    deliveries.failed());
            case DONE -> LOG.infof("%s summaries for %s: %d sent", frequency, window.periodKey(), deliveries.sent());
        }
        forget(frequency);
    }

    private void forget(Frequency frequency) {
        settings.remove(runKey(frequency));
        sentWith.remove(frequency);
    }

    private void logSuperseded(SummaryRun earlier) {
        LOG.warnf("%s summaries for %s replaced by a new run (attempts made: %d); subscribers it had not reached "
                        + "are mailed only by the new run", earlier.frequency(), earlier.window(context.zone()).periodKey(),
                earlier.attempt());
    }

    /** A retry of a run that already sent reuses its data, so every subscriber gets the same summary. */
    private Context dataFor(SummaryRun run, SummaryWindow window) {
        Gathered gathered = sentWith.get(run.frequency());
        if (gathered != null && gathered.run().isSameRunAs(run)) {
            return gathered.data();
        }
        boolean syncDegraded = sync.syncAll().stream().anyMatch(SyncService.Result::transientFailure);
        Context data = gather(window);
        return syncDegraded ? data.asDegraded() : data;
    }

    private Optional<SummaryRun> pending(Frequency frequency) {
        Optional<String> stored = settings.get(runKey(frequency));
        Optional<SummaryRun> run = stored.flatMap(value -> SummaryRun.decode(frequency, value));
        if (stored.isPresent() && run.isEmpty()) {
            LOG.warnf("Dropping unreadable stored %s summary run: %s", frequency, stored.get());
            settings.remove(runKey(frequency));
        }
        return run;
    }

    private Optional<Instant> until(Frequency frequency) {
        return settings.get(untilKey(frequency)).map(Instant::parse);
    }

    private Deliveries deliverDue(Frequency frequency, SummaryWindow window, Context data) {
        int sent = 0;
        int failed = 0;
        for (Subscription subscription : subscriptions.findWanting(frequency)) {
            if (dispatches.claim(subscription.id(), frequency, window.periodKey(), context.clock().instant())) {
                Delivery delivery = deliver(subscription, frequency, window, data);
                sent += delivery == Delivery.SENT ? 1 : 0;
                failed += delivery == Delivery.FAILED ? 1 : 0;
            }
        }
        return new Deliveries(sent, failed);
    }

    private static String untilKey(Frequency frequency) {
        return settingKey(frequency, "until");
    }

    private static String runKey(Frequency frequency) {
        return settingKey(frequency, "run");
    }

    private static String settingKey(Frequency frequency, String name) {
        return "summary." + frequency.name().toLowerCase(Locale.ROOT) + "." + name;
    }

    private Delivery deliver(Subscription subscription, Frequency frequency, SummaryWindow window, Context data) {
        try {
            Summary summary = build(subscription, frequency, window, data);
            if (summary.isEmpty()) {
                return Delivery.NOTHING_NEW;
            }
            send(subscription, summary);
            return Delivery.SENT;
        } catch (RuntimeException e) {
            dispatches.release(subscription.id(), frequency, window.periodKey());
            LOG.errorf(e, "Summary to subscription %s failed", subscription.id());
            return Delivery.FAILED;
        }
    }

    /** Sends the summary right now, ignoring the once-per-period rule (the "send now" button). */
    public Summary sendNow(Subscription subscription, Frequency frequency) {
        Summary summary = preview(subscription, frequency);
        send(subscription, summary);
        return summary;
    }

    public Summary preview(Subscription subscription, Frequency frequency) {
        SummaryWindow window = SummaryWindow.of(frequency, context.now());
        return build(subscription, frequency, window, gather(window));
    }

    private record Context(Map<String, String> names, List<TimelineEntry> news, Map<String, List<AgendaItem>> agendas,
                           boolean degraded) {
        Context asDegraded() {
            return new Context(names, news, agendas, true);
        }
    }

    private Context gather(SummaryWindow window) {
        Map<String, String> names = childService.names();
        List<TimelineEntry> news = timeline.findNoticed(window.newSince(), window.newUntil());
        Map<String, List<AgendaItem>> agendas = new HashMap<>();
        boolean degraded = false;
        for (String id : names.keySet()) {
            try {
                agendas.put(id, childService.agenda(id, window.upcomingFrom(), window.upcomingTo()));
            } catch (LibrusException e) {
                LOG.warnf("Agenda of %s unavailable for summary: %s", id, e.getMessage());
                agendas.put(id, List.of());
                degraded |= SyncService.isTransient(e);
            }
        }
        return new Context(names, news, agendas, degraded);
    }

    private Summary build(Subscription subscription, Frequency frequency, SummaryWindow window, Context data) {
        return SummaryBuilder.build(subscription, frequency, window, context.locale(), data.names(), data.news(),
                data.agendas());
    }

    private void send(Subscription subscription, Summary summary) {
        mailer.send(Mail.withHtml(subscription.email().value(), SummaryRenderer.subject(summary), SummaryRenderer.html(summary))
                .setText(SummaryRenderer.text(summary)));
    }
}
