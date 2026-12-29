package com.kant.cardhub.shipment.application;

import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.domain.OrderStatus;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.shipment.application.port.ShipmentTrackingPort;
import com.kant.cardhub.shipment.domain.Shipment;
import com.kant.cardhub.shipment.domain.ShipmentEvent;
import com.kant.cardhub.notification.application.NotificationCommand;
import com.kant.cardhub.notification.application.NotificationService;
import com.kant.cardhub.notification.domain.NotificationType;
import com.kant.cardhub.shipment.domain.ShipmentStatus;
import com.kant.cardhub.shipment.infrastructure.ShipmentEventRepository;
import com.kant.cardhub.shipment.infrastructure.ShipmentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service
public class ShipmentTrackingFinalizer {

    private final ShipmentRepository shipmentRepository;
    private final ShipmentEventRepository eventRepository;
    private final OrderRepository orderRepository;
    private final Clock clock;
    private final NotificationService notifications;

    public ShipmentTrackingFinalizer(
            ShipmentRepository shipmentRepository,
            ShipmentEventRepository eventRepository,
            OrderRepository orderRepository,
            Clock clock, NotificationService notifications
    ) {
        this.shipmentRepository = shipmentRepository;
        this.eventRepository = eventRepository;
        this.orderRepository = orderRepository;
        this.clock = clock;
        this.notifications=notifications;
    }

    @Transactional
    public void apply(UUID shipmentId, ShipmentTrackingPort.TrackingResult result) {
        Shipment snapshot = shipmentRepository.findById(shipmentId)
                .orElseThrow(() -> new IllegalArgumentException("Shipment not found: " + shipmentId));
        if (!snapshot.matchesTracking(result.carrierCode(), result.trackingNumber())) {
            return;
        }
        Order order = null;
        if (result.status() == ShipmentStatus.DELIVERED || result.status()==ShipmentStatus.EXCEPTION) {
            order = orderRepository.findByIdForUpdate(snapshot.getOrderId()).orElseThrow();
        }
        Shipment shipment = shipmentRepository.findByIdForUpdate(shipmentId).orElseThrow();
        if (!shipment.matchesTracking(result.carrierCode(), result.trackingNumber())) {
            return;
        }
        Instant now = clock.instant();
        boolean held=shipment.getStatus()==ShipmentStatus.EXCEPTION
                && !("manual-delivered:"+shipment.getOrderId()).equals(result.providerEventKey());
        if(held) shipment.trackingFailed(now);
        boolean changed = !held && shipment.applyTrackingStatus(result.status(), result.eventAt(), now, order==null?null:order.getPaidAt());
        if (result.providerEventKey() == null) {
            eventRepository.save(ShipmentEvent.create(
                    shipmentId, null, result.status(), result.description(), result.eventAt(), now));
        } else {
            String description = result.description() == null ? "" : result.description();
            eventRepository.insertIgnoringDuplicate(
                    UUID.randomUUID(), shipmentId, result.providerEventKey(), result.status().name(),
                    description.substring(0, Math.min(500, description.length())),
                    result.eventAt() == null ? now : result.eventAt(), now);
        }
        if (changed && order!=null && shipment.getStatus()==ShipmentStatus.EXCEPTION) {
            for(UUID user:java.util.List.of(order.getBuyerId(),order.getSellerId()))
                notifications.send(new NotificationCommand(user,NotificationType.DELIVERY_DELAY,
                    "배송 중 문제가 확인됐습니다.","주문 "+order.getOrderNo()+"의 배송 이력을 확인해 주세요.",
                    "ORDER",order.getId(),"shipment-exception:"+shipmentId+":"+user));
        }
        if (changed && shipment.getStatus() == ShipmentStatus.DELIVERED
                && order != null && order.getStatus() == OrderStatus.SHIPPED) {
            order.markDelivered(shipment.getDeliveredAt());
            notifications.send(new NotificationCommand(order.getBuyerId(),NotificationType.DELIVERED,
                    "배송이 완료됐습니다.","받은 카드를 확인하고 구매확정해 주세요.",
                    "ORDER",order.getId(),"delivered:"+order.getId()));
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(UUID shipmentId) {
        shipmentRepository.findByIdForUpdate(shipmentId)
                .ifPresent(shipment -> shipment.trackingFailed(clock.instant()));
    }
}
