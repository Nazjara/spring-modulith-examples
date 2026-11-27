package com.nazjara.brewery;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.modulith.events.CompletedEventPublications;
import org.springframework.modulith.events.FailedEventPublications;
import org.springframework.modulith.events.ResubmissionOptions;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Keeps the Event Publication Registry moving: abandons publications that failed too often, resubmits the other
 * failed ones and purges completed ones.
 * <p>
 * The registry stores one {@code event_publication} row per event and listener in the publishing transaction and
 * marks it {@code COMPLETED} in the listener's transaction or {@code FAILED} after the listener threw; the staleness
 * monitor ({@code spring.modulith.events.staleness.*}) marks rows stuck in {@code PUBLISHED}, {@code PROCESSING} or
 * {@code RESUBMITTED} as {@code FAILED}. Nothing in Modulith retries a failed row on its own, so this class does:
 * every run hands the oldest {@code FAILED} rows to {@link FailedEventPublications#resubmit}, which claims each row
 * with a conditional update ({@code RESUBMITTED}, attempt count + 1) before invoking the listener again. Every
 * instance runs the same schedule; the claim makes sure only one of them re-runs a given row. The runs are
 * deliberately not transactional: an enclosing transaction would keep the claimed rows locked while the
 * asynchronously invoked listener tries to mark them {@code PROCESSING}.
 * <p>
 * Before resubmitting, each run calls {@link FailedEventPublications#applyAbandonPolicy()}, which marks every
 * {@code FAILED} row whose stored attempt count reached
 * {@code spring.modulith.events.resubmission.abandon-after-attempts} as {@code ABANDONED}: never resubmitted again,
 * kept for an operator ({@code AbandonedEventsEndpoint}). Modulith also applies that limit when a listener fails,
 * but there it compares the count read before the resubmission incremented it, so the listener would run once more
 * than configured; and rows the staleness monitor fails (a listener that hangs instead of throwing) are not checked
 * at all. Applying the policy here, against the stored count, caps both at exactly the configured number of
 * attempts. The update is conditional on {@code FAILED}, so concurrent runs on several instances are safe. Replaces
 * the JMS broker's redelivery limit, after which failed messages moved to a dead-letter queue.
 * <p>
 * {@code @EnableScheduling} is declared here although {@code spring-modulith-moments} already enables it, so these
 * tasks and the staleness monitor do not depend on Moments staying enabled.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(EventPublicationMaintenanceProperties.class)
@RequiredArgsConstructor
class EventPublicationMaintenance implements SchedulingConfigurer {

    private final FailedEventPublications failedPublications;
    private final CompletedEventPublications completedPublications;
    private final EventPublicationMaintenanceProperties properties;

    /**
     * Registers the abandon-and-resubmit and purge tasks as fixed-delay tasks, so a slow run never overlaps the next
     * one.
     *
     * @param registrar the scheduler's task registrar
     */
    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        var resubmission = properties.resubmission();
        var options = ResubmissionOptions.defaults()
                .withMinAge(resubmission.minAge())
                .withMaxInFlight(resubmission.maxInFlight());
        registrar.addFixedDelayTask(() -> {
            failedPublications.applyAbandonPolicy();
            failedPublications.resubmit(options);
        }, resubmission.interval());

        var purge = properties.purge();
        registrar.addFixedDelayTask(
                () -> completedPublications.deletePublicationsOlderThan(purge.retention()), purge.interval());
    }
}
