package com.nazjara.brewery.order.internal;

import com.nazjara.brewery.order.OrderAllocated;
import com.nazjara.brewery.order.OrderAllocationFailed;
import com.nazjara.brewery.order.OrderStatus;

import java.util.function.UnaryOperator;

import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.modulith.observability.ModulithContext;
import org.springframework.modulith.observability.ModulithObservations.HighKeys;
import org.springframework.modulith.observability.ModulithObservations.LowKeys;
import org.springframework.stereotype.Component;

/**
 * Applies allocation replies to the order.
 * <p>
 * {@code @ApplicationModuleListener} combines {@code @Async}, {@code @Transactional(REQUIRES_NEW)} and
 * {@code @TransactionalEventListener} (after commit): each reply is handled on a task-executor thread, in a new
 * transaction, once the allocating transaction has committed. An exception here rolls back only the status update; the
 * allocation stays committed, the Event Publication Registry marks the reply's publication {@code FAILED}, and
 * {@code EventPublicationMaintenance} resubmits it later.
 * <p>
 * Delivery through the registry is at-least-once. The registry marks the publication completed inside this
 * listener's transaction, so a crash after the commit does not repeat the reply; but a slow listener that outlives its
 * staleness threshold is resubmitted while the first run may still commit, and the reply arrives twice. A reply for an
 * order that is no longer {@code NEW} has therefore already been applied and is ignored instead of failing on the
 * status transition. The order is read with {@code SELECT … FOR UPDATE}: a duplicate handled at the same time waits
 * for the first one to commit and then sees the new status, instead of also reading {@code NEW} and later
 * overwriting a cancellation made in between.
 * <p>
 * The parameter types belong to {@code order}'s own API, so listening adds no dependency on the module that publishes
 * them. Replaces {@code beer-order-service}'s JMS {@code AllocationResultListener} on
 * {@code ALLOCATE_ORDER_RESPONSE_QUEUE}.
 * <p>
 * Modulith's observability creates a span when a call enters a module through a controller, an exposed bean or a
 * listener for <em>another</em> module's event. This class is internal and its events are {@code order}'s own, so it
 * gets none, and the last step of the allocation flow would be missing from traces and metrics. The observation here
 * uses Modulith's name and tags, so it counts in the same {@code module.invocations} timer. The module tags are set
 * explicitly because Modulith otherwise copies them from the parent span, which is {@code inventory}'s listener. It
 * runs inside the listener's transaction, so a failure at commit is not recorded on it. Replaces the span Spring Cloud
 * Sleuth created around the JMS listener for Zipkin.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class AllocationResultListener {

    private static final KeyValues MODULE_ENTRY = KeyValues.of(
            LowKeys.MODULE_IDENTIFIER.withValue("order"),
            LowKeys.MODULE_NAME.withValue("Order"),
            LowKeys.INVOCATION_TYPE.withValue("event-listener"));

    private final BeerOrderRepository orders;
    private final ObservationRegistry observations;

    @ApplicationModuleListener
    void on(OrderAllocated event) {
        observed(event, () -> update(event.orderId(), BeerOrder::markAllocated));
    }

    @ApplicationModuleListener
    void on(OrderAllocationFailed event) {
        observed(event, () -> update(event.orderId(), BeerOrder::markAllocationFailed));
    }

    private void observed(Object event, Runnable handler) {
        Observation.createNotStarted(ModulithContext.DEFAULT_CONVENTION_NAME, observations)
                .contextualName("Order > c.n.b.o.internal.AllocationResultListener.on(c.n.b.o.%s)"
                        .formatted(event.getClass().getSimpleName()))
                .lowCardinalityKeyValues(MODULE_ENTRY)
                .highCardinalityKeyValue(HighKeys.MODULE_METHOD.withValue("on"))
                .observe(handler);
    }

    private void update(long orderId, UnaryOperator<BeerOrder> transition) {
        var order = orders.findLockedById(orderId)
                .orElseThrow(() -> new IllegalStateException("Order %d not found".formatted(orderId)));
        if (order.status() != OrderStatus.NEW) {
            log.info("Order {} is already {}, ignoring repeated reply", orderId, order.status());
            return;
        }
        var updated = orders.save(transition.apply(order));
        log.info("Order {} is now {}", orderId, updated.status());
    }
}
