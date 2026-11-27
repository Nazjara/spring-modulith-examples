package com.nazjara.brewery.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.nazjara.brewery.EventPublicationRows;
import com.nazjara.brewery.EventPublicationRows.Row;
import com.nazjara.brewery.TestcontainersConfiguration;
import com.nazjara.brewery.order.internal.BeerOrder;
import com.nazjara.brewery.order.internal.BeerOrderRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatcher;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.AbandonedEventPublications;
import org.springframework.modulith.events.EventPublication;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.modulith.test.ApplicationModuleTest.BootstrapMode;
import org.springframework.modulith.test.AssertablePublishedEvents;
import org.springframework.modulith.test.Scenario;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/**
 * Tests the {@code order} module with its direct dependencies: {@code DIRECT_DEPENDENCIES} bootstraps {@code order}
 * plus {@code catalog}, because {@code OrderService} injects {@code CatalogService}. {@code catalog} is cheap and
 * deterministic, so it runs for real instead of being mocked. {@code inventory} only listens to {@code order}'s events,
 * so it is not a dependency and stays out: nobody answers {@code OrderPlaced}, and the test publishes
 * {@code inventory}'s replies itself. In the microservices version this was a {@code beer-order-service} test with a
 * JMS harness standing in for {@code beer-inventory-service}.
 * <p>
 * The Event Publication Registry tests run the real resubmission schedule ({@code EventPublicationMaintenance}, a
 * root-package bean and therefore part of every module test), shortened to a fraction of a second. A failure is
 * simulated by making the repository spy throw, once like a dropped database connection or every time like a bug.
 * The listener failing every time is also what brings rows to {@code /actuator/abandonedevents}, so the endpoint
 * (root package as well) is tested here.
 */
@ApplicationModuleTest(BootstrapMode.DIRECT_DEPENDENCIES)
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "brewery.events.resubmission.interval=PT0.2S",
        "brewery.events.resubmission.min-age=PT0S"})
@RequiredArgsConstructor
class OrderModuleTests {

    private static final String MANGO_BOBS_UPC = "0631234200036";
    private static final String ABANDON_AFTER_ATTEMPTS = "spring.modulith.events.resubmission.abandon-after-attempts";

    private final OrderService orders;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final AbandonedEventPublications abandonedPublications;
    private final MockMvcTester mvc;
    private final Environment environment;

    @MockitoSpyBean
    private BeerOrderRepository repository;

    @Test
    void placingOrderPublishesOrderPlacedWithItsLines(AssertablePublishedEvents events) {
        var order = place();

        assertThat(events).contains(OrderPlaced.class)
                .matchingValue(OrderPlaced::orderId, order.id())
                .matchingValue(OrderPlaced::lines, List.of(new LineItem(MANGO_BOBS_UPC, 2)));
    }

    @Test
    void allocatedReplyMarksOrderAllocated(Scenario scenario) {
        var order = place();

        scenario.publish(new OrderAllocated(order.id()))
                .andWaitForStateChange(() -> statusOf(order.id()), OrderStatus.ALLOCATED::equals);
    }

    @Test
    void allocationFailedReplyMarksOrderAllocationFailed(Scenario scenario) {
        var order = place();

        scenario.publish(new OrderAllocationFailed(order.id()))
                .andWaitForStateChange(() -> statusOf(order.id()), OrderStatus.ALLOCATION_FAILED::equals);
    }

    @Test
    void failedReplyIsResubmittedUntilItCompletes(Scenario scenario) {
        var order = place();
        var delegateToRepository = mockingDetails(repository).getMockCreationSettings().getDefaultAnswer();
        doThrow(new TransientDataAccessResourceException("Connection reset"))
                .doAnswer(delegateToRepository)
                .when(repository).save(argThat(savedOrder(order)));

        scenario.publish(new OrderAllocated(order.id()))
                .andWaitForStateChange(() -> EventPublicationRows.of(jdbc, OrderAllocated.class, order.id()),
                        rows -> rows.equals(List.of(new Row("COMPLETED", 2))));

        assertThat(statusOf(order.id())).isEqualTo(OrderStatus.ALLOCATED);
    }

    @Test
    void replyFailingEveryTimeIsAbandonedAfterExactlyTheConfiguredAttempts(Scenario scenario) {
        var order = place();
        failEverySaveOf(order);

        scenario.publish(new OrderAllocated(order.id()))
                .andWaitForStateChange(() -> EventPublicationRows.of(jdbc, OrderAllocated.class, order.id()),
                        rows -> rows.equals(List.of(new Row("ABANDONED", abandonAfterAttempts()))));

        verify(repository, times(abandonAfterAttempts())).save(argThat(savedOrder(order)));
        assertThat(statusOf(order.id())).isEqualTo(OrderStatus.NEW);
    }

    @Test
    void abandonedReplyIsListedForAnOperator(Scenario scenario) {
        var order = place();
        abandonReplyTo(order, scenario);

        var listed = mvc.get().uri("/actuator/abandonedevents");

        var json = assertThat(listed).hasStatusOk().bodyJson();
        var entry = "$[?(@.event.orderId == %d)]".formatted(order.id());
        json.extractingPath(entry + ".eventType").asArray().containsExactly(OrderAllocated.class.getName());
        json.extractingPath(entry + ".attempts").asArray().containsExactly(abandonAfterAttempts());
    }

    @Test
    void handledAbandonedReplyIsDeletedByAnOperator(Scenario scenario) {
        var order = place();
        var publicationId = abandonReplyTo(order, scenario);

        var deleted = mvc.delete().uri("/actuator/abandonedevents/{id}", publicationId);

        assertThat(deleted).hasStatus(HttpStatus.NO_CONTENT);
        assertThat(EventPublicationRows.of(jdbc, OrderAllocated.class, order.id())).isEmpty();
    }

    @Test
    void deletingUnknownPublicationIsNotFound() {
        var deleted = mvc.delete().uri("/actuator/abandonedevents/{id}", UUID.randomUUID());

        assertThat(deleted).hasStatus(HttpStatus.NOT_FOUND);
    }

    @Test
    void repeatedReplyIsIgnored(Scenario scenario) {
        var order = place();
        scenario.publish(new OrderAllocated(order.id()))
                .andWaitForStateChange(() -> EventPublicationRows.of(jdbc, OrderAllocated.class, order.id()),
                        rows -> rows.equals(List.of(Row.COMPLETED_FIRST_TIME)));

        scenario.publish(new OrderAllocated(order.id()))
                .andWaitForStateChange(() -> EventPublicationRows.of(jdbc, OrderAllocated.class, order.id()),
                        rows -> rows.equals(List.of(Row.COMPLETED_FIRST_TIME, Row.COMPLETED_FIRST_TIME)));

        assertThat(statusOf(order.id())).isEqualTo(OrderStatus.ALLOCATED);
    }

    @Test
    void replyListenerIsObservedAsEntryIntoOrder(Scenario scenario) {
        var order = place();
        var invocationsBefore = replyListenerInvocations();

        scenario.publish(new OrderAllocated(order.id()))
                .andWaitForStateChange(this::replyListenerInvocations, count -> count > invocationsBefore);
    }

    private UUID abandonReplyTo(OrderInfo order, Scenario scenario) {
        failEverySaveOf(order);
        var reply = new OrderAllocated(order.id());
        scenario.publish(reply).andWaitForStateChange(() -> abandonedPublicationOf(reply));
        return abandonedPublicationOf(reply).orElseThrow();
    }

    private Optional<UUID> abandonedPublicationOf(OrderAllocated reply) {
        return abandonedPublications.findAll().stream()
                .filter(publication -> publication.getEvent().equals(reply))
                .map(EventPublication::getIdentifier)
                .findFirst();
    }

    private void failEverySaveOf(OrderInfo order) {
        doThrow(new IllegalStateException("Bug in the listener"))
                .when(repository).save(argThat(savedOrder(order)));
    }

    private ArgumentMatcher<BeerOrder> savedOrder(OrderInfo order) {
        return saved -> order.id().equals(saved.id());
    }

    private int abandonAfterAttempts() {
        return environment.getRequiredProperty(ABANDON_AFTER_ATTEMPTS, Integer.class);
    }

    private OrderInfo place() {
        return orders.place(new PlaceOrder("tasting-room", List.of(new LineItem(MANGO_BOBS_UPC, 2))));
    }

    private long replyListenerInvocations() {
        return meters.find("module.invocations")
                .tags("module.identifier", "order", "module.invocation-type", "event-listener")
                .timers().stream()
                .mapToLong(Timer::count)
                .sum();
    }

    private OrderStatus statusOf(long orderId) {
        return orders.findById(orderId).map(OrderInfo::status).orElseThrow();
    }
}
