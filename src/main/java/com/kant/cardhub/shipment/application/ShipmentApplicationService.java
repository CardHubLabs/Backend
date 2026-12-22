package com.kant.cardhub.shipment.application;

import com.kant.cardhub.order.application.CommerceEventPublisher;
import com.kant.cardhub.order.application.port.CommerceEvent;
import com.kant.cardhub.order.application.port.CommerceEventType;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import com.kant.cardhub.shipment.domain.Shipment;
import com.kant.cardhub.shipment.domain.ShipmentEvent;
import com.kant.cardhub.shipment.domain.ShipmentStatus;
import com.kant.cardhub.shipment.infrastructure.ShipmentEventRepository;
import com.kant.cardhub.shipment.infrastructure.ShipmentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.kant.cardhub.common.security.SensitiveDataCipher;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class ShipmentApplicationService {

    private final OrderRepository orderRepository;
    private final ShipmentRepository shipmentRepository;
    private final ShipmentEventRepository eventRepository;
    private final CommerceEventPublisher eventPublisher;
    private final ShippingCarrierService carrierService;
    private final Clock clock;
    private final SensitiveDataCipher cipher;

    public ShipmentApplicationService(
            OrderRepository orderRepository,
            ShipmentRepository shipmentRepository,
            ShipmentEventRepository eventRepository,
            CommerceEventPublisher eventPublisher,
            ShippingCarrierService carrierService,
            SensitiveDataCipher cipher,
            Clock clock
    ) {
        this.orderRepository = orderRepository;
        this.shipmentRepository = shipmentRepository;
        this.eventRepository = eventRepository;
        this.eventPublisher = eventPublisher;
        this.carrierService = carrierService;
        this.cipher=cipher;
        this.clock = clock;
    }

    @Transactional
    public Shipment register(UUID sellerId, UUID orderId, String carrierCode, String trackingNumber) {
        String activeCarrierCode = carrierService.requireActiveCode(carrierCode);
        if (shipmentRepository.findByOrderId(orderId).isPresent()) {
            throw new IllegalStateException("Shipment is already registered");
        }
        Order order = lockOrder(orderId);
        Instant now = clock.instant();
        order.markShipped(sellerId, now);
        verifyParcel(order,activeCarrierCode,trackingNumber);
        Shipment shipment = shipmentRepository.save(
                Shipment.register(orderId, sellerId, activeCarrierCode, trackingNumber, now));
        eventRepository.save(ShipmentEvent.create(
                shipment.getId(), "registered:" + shipment.getId(), ShipmentStatus.READY,
                "Shipment registered", now, now));
        eventPublisher.publish(CommerceEvent.orderEvent(
                CommerceEventType.SHIPPED, order.getBuyerId(), order.getId(), now));
        return shipment;
    }

    @Transactional
    public Shipment update(UUID sellerId, UUID orderId, String carrierCode, String trackingNumber) {
        String activeCarrierCode = carrierService.requireActiveCode(carrierCode);
        Order order=lockOrder(orderId);
        Shipment shipment = shipmentRepository.findByOrderIdForUpdate(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Shipment not found for order: " + orderId));
        shipment.updateTracking(sellerId, activeCarrierCode, trackingNumber, clock.instant());
        verifyParcel(order,activeCarrierCode,trackingNumber);
        return shipment;
    }

    private void verifyParcel(Order order,String carrier,String tracking) {
        String number=tracking.trim();
        shipmentRepository.lockParcel(carrier+":"+number);
        for (var otherId:shipmentRepository.sameParcel(carrier,number,order.getId())) {
            var other=orderRepository.findById(otherId).orElseThrow();
            if (!other.getSellerId().equals(order.getSellerId()) || !other.getBuyerId().equals(order.getBuyerId())
                    || other.getShippingAddressSchemaVersion()!=order.getShippingAddressSchemaVersion()
                    || !destination(other).equals(destination(order)))
                throw new IllegalStateException("다른 배송에 사용 중인 운송장입니다.");
        }
    }

    private String destination(Order order) {
        return cipher.decrypt(new SensitiveDataCipher.EncryptedValue(order.getShippingAddressCiphertext(),
                order.getShippingAddressKeyVersion()));
    }

    @Transactional(readOnly = true)
    public Shipment getForParticipant(UUID actorId, UUID orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));
        if (!actorId.equals(order.getBuyerId()) && !actorId.equals(order.getSellerId())) {
            throw new SecurityException("Only order participants may view shipment details");
        }
        return shipmentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Shipment not found for order: " + orderId));
    }

    @Transactional(readOnly = true)
    public List<ShipmentEvent> timeline(UUID actorId, UUID orderId) {
        Shipment shipment = getForParticipant(actorId, orderId);
        return eventRepository.findByShipmentIdOrderByEventAtDesc(shipment.getId());
    }

    private Order lockOrder(UUID orderId) {
        return orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));
    }
}
