package com.nazjara.brewery;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.endpoint.annotation.DeleteOperation;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.boot.actuate.endpoint.web.annotation.WebEndpoint;
import org.springframework.modulith.events.AbandonedEventPublications;
import org.springframework.modulith.events.EventPublication;
import org.springframework.stereotype.Component;

/**
 * Operator view of the event publications the registry gave up on, at {@code /actuator/abandonedevents}.
 * <p>
 * A publication becomes {@code ABANDONED} once it failed as often as
 * {@code spring.modulith.events.resubmission.abandon-after-attempts} allows (see
 * {@link EventPublicationMaintenance}). Modulith then never resubmits it and has no API to revive it, so the
 * business step it carried (an allocation, a status update) has not happened and needs a person: the order it refers
 * to is in the listed event. Once that is handled by hand, deleting the row through this endpoint removes it from the
 * list. Abandoned rows are never deleted automatically: a purge would silently drop cases nobody has looked at.
 * <p>
 * Only abandoned rows are listed: {@code FAILED} rows are still being retried and need no one, and the registry's API
 * has no query for them. The API does not expose a publication's listener either; the event type identifies it here,
 * because each of the app's event types has a single listener. Replaces browsing and deleting messages on the JMS
 * broker's dead-letter queue.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@WebEndpoint(id = "abandonedevents")
class AbandonedEventsEndpoint {

    private final AbandonedEventPublications abandonedPublications;

    /**
     * Lists all abandoned publications, oldest first.
     *
     * @return one entry per abandoned event and listener
     */
    @ReadOperation
    public List<AbandonedPublication> abandoned() {
        return abandonedPublications.findAll().stream()
                .sorted()
                .map(AbandonedPublication::of)
                .toList();
    }

    /**
     * Deletes one abandoned publication after an operator has handled it.
     *
     * @param id identifier of the publication, as listed by {@link #abandoned()}
     * @return {@code 204} when deleted, {@code 404} when no abandoned publication has this identifier
     */
    @DeleteOperation
    public WebEndpointResponse<Void> delete(@Selector UUID id) {
        var publication = abandonedPublications.findAll().stream()
                .filter(it -> it.getIdentifier().equals(id))
                .findFirst();
        if (publication.isEmpty()) {
            return new WebEndpointResponse<>(WebEndpointResponse.STATUS_NOT_FOUND);
        }

        abandonedPublications.deletePublications(it -> it.getIdentifier().equals(id));
        log.info("Deleted abandoned event publication {}", AbandonedPublication.of(publication.get()));
        return new WebEndpointResponse<>(WebEndpointResponse.STATUS_NO_CONTENT);
    }

    /**
     * One abandoned publication.
     *
     * @param id          identifier, used to delete it
     * @param eventType   class of the event
     * @param event       the event itself
     * @param publishedAt when the event was published
     * @param abandonedAt when the registry gave up on it
     * @param attempts    how often the listener was invoked
     */
    record AbandonedPublication(UUID id, String eventType, Object event, Instant publishedAt, Instant abandonedAt,
                                int attempts) {

        static AbandonedPublication of(EventPublication publication) {
            return new AbandonedPublication(publication.getIdentifier(),
                    publication.getEvent().getClass().getName(), publication.getEvent(),
                    publication.getPublicationDate(), publication.getCompletionDate().orElse(null),
                    publication.getCompletionAttempts());
        }
    }
}
