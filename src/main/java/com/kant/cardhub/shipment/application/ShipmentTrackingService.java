package com.kant.cardhub.shipment.application;

import com.kant.cardhub.shipment.application.port.ShipmentTrackingPort;
import com.kant.cardhub.shipment.domain.Shipment;
import com.kant.cardhub.shipment.domain.ShipmentStatus;
import com.kant.cardhub.shipment.infrastructure.ShipmentRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class ShipmentTrackingService {

    private final ShipmentRepository shipmentRepository;
    private final ShipmentTrackingPort trackingPort;
    private final ShipmentTrackingFinalizer finalizer;
    private final Clock clock;

    public ShipmentTrackingService(
            ShipmentRepository shipmentRepository,
            ShipmentTrackingPort trackingPort,
            ShipmentTrackingFinalizer finalizer,
            Clock clock
    ) {
        this.shipmentRepository = shipmentRepository;
        this.trackingPort = trackingPort;
        this.finalizer = finalizer;
        this.clock = clock;
    }

    @org.springframework.beans.factory.annotation.Value("${cardhub.worker.tracking-limit-per-minute:100}")
    private int budget=100;

    private final java.util.Map<String,ShipmentTrackingPort.TrackingResult> cache=new java.util.HashMap<>();
    private long minute;
    private int used;

    private synchronized ShipmentTrackingPort.TrackingResult lookup(Shipment shipment) {
        long now=clock.instant().getEpochSecond()/60;
        if(minute!=now){ minute=now; used=0; cache.clear(); }
        String key=shipment.getCarrierCode()+":"+shipment.getTrackingNumber();
        if(cache.containsKey(key)) return cache.get(key);
        if(used>=budget) return null;
        used++;
        var result=trackingPort.track(shipment.getCarrierCode(),shipment.getTrackingNumber());
        cache.put(key,result);
        return result;
    }

    public void poll(UUID shipmentId) { poll(shipmentId,false); }

    public void pollOrFail(UUID shipmentId) { poll(shipmentId,true); }

    private void poll(UUID shipmentId,boolean propagate) {
        Shipment shipment = shipmentRepository.findById(shipmentId)
                .orElseThrow(() -> new IllegalArgumentException("Shipment not found: " + shipmentId));
        try {
            var result=lookup(shipment);
            if(result==null) return;
            finalizer.apply(shipmentId, result);
        } catch (RuntimeException exception) {
            finalizer.recordFailure(shipmentId);
            if(propagate) throw exception;
        }
    }

    public void markDeliveredBySystem(UUID orderId, Instant deliveredAt) {
        Shipment shipment = shipmentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Shipment not found for order: " + orderId));
        Instant effectiveDeliveredAt = deliveredAt == null ? clock.instant() : deliveredAt;
        if (effectiveDeliveredAt.isBefore(shipment.getCreatedAt()) || effectiveDeliveredAt.isAfter(clock.instant())) {
            throw new IllegalArgumentException("Delivered time must be between shipment creation and now");
        }
        finalizer.apply(shipment.getId(), new ShipmentTrackingPort.TrackingResult(
                shipment.getCarrierCode(),
                shipment.getTrackingNumber(),
                ShipmentStatus.DELIVERED,
                "manual-delivered:" + orderId,
                "Manually marked delivered by an administrator",
                effectiveDeliveredAt));
    }

    @Transactional(readOnly = true)
    public List<UUID> findDue(int limit) {
        return shipmentRepository.findTrackingDueIds(
                ShipmentStatus.DELIVERED, clock.instant(), PageRequest.of(0, bounded(limit)));
    }

    private static int bounded(int limit) {
        return Math.max(1, Math.min(limit, 500));
    }
}
