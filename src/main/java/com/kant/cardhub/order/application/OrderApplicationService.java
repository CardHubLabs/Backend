package com.kant.cardhub.order.application;

import com.kant.cardhub.operations.SellerService;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.common.security.SensitiveDataCipher;
import com.kant.cardhub.order.application.port.AcceptedOfferPort;
import com.kant.cardhub.order.application.port.ListingReservationPort;
import com.kant.cardhub.order.application.port.ListingSnapshot;
import com.kant.cardhub.order.application.port.PurchasedCartCleanupPort;
import com.kant.cardhub.order.application.port.OrderDeliveryProjectionPort;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.domain.OrderStatus;
import com.kant.cardhub.order.domain.OrderItemDraft;
import com.kant.cardhub.order.domain.ShippingAddressSnapshot;
import com.kant.cardhub.order.infrastructure.OrderRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

@Service
public class OrderApplicationService {

    private final com.kant.cardhub.user.application.TradeAccess access;
    private final OrderRepository orderRepository;
    private final ListingReservationPort listingReservationPort;
    private final SensitiveDataCipher sensitiveDataCipher;
    private final AcceptedOfferPort acceptedOfferPort;
    private final PurchasedCartCleanupPort purchasedCartCleanupPort;
    private final ShippingAddressCodec shippingAddressCodec;
    private final OrderDeliveryProjectionPort orderDeliveryProjectionPort;
    private final SellerService sellers;
    private final com.kant.cardhub.operations.CheckoutPolicy checkout;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Value("${cardhub.fee-waived:true}")
    private boolean feeWaived;
    @org.springframework.beans.factory.annotation.Value("${cardhub.fee-waived-until:}")
    private String waiverEnd;

    public OrderApplicationService(
            com.kant.cardhub.user.application.TradeAccess access,
            OrderRepository orderRepository,
            ListingReservationPort listingReservationPort,
            SensitiveDataCipher sensitiveDataCipher,
            AcceptedOfferPort acceptedOfferPort,
            PurchasedCartCleanupPort purchasedCartCleanupPort,
            ShippingAddressCodec shippingAddressCodec,
            OrderDeliveryProjectionPort orderDeliveryProjectionPort,
            com.kant.cardhub.operations.CheckoutPolicy checkout,
            SellerService sellers,
            Clock clock
    ) {
        this.access = access;
        this.orderRepository = orderRepository;
        this.listingReservationPort = listingReservationPort;
        this.sensitiveDataCipher = sensitiveDataCipher;
        this.acceptedOfferPort = acceptedOfferPort;
        this.purchasedCartCleanupPort = purchasedCartCleanupPort;
        this.shippingAddressCodec = shippingAddressCodec;
        this.orderDeliveryProjectionPort = orderDeliveryProjectionPort;
        this.clock = clock;
        this.sellers = sellers;
        this.checkout = checkout;
    }

    @Transactional
    @Deprecated(since = "v1", forRemoval = false)
    public Order create(UUID buyerId, List<UUID> requestedListingIds, String shippingAddress) {
        return createInternal(buyerId, requestedListingIds, requireLegacyAddress(shippingAddress), (short) 1, null);
    }

    @Transactional
    public Order create(
            UUID buyerId,
            List<UUID> requestedListingIds,
            ShippingAddressSnapshot shippingAddress
    ) {
        return createInternal(
                buyerId, requestedListingIds, shippingAddressCodec.encode(shippingAddress), (short) 2, null);
    }

    @Transactional
    @Deprecated(since = "v1", forRemoval = false)
    public Order createSingle(
            UUID buyerId,
            UUID listingId,
            UUID acceptedOfferId,
            String shippingAddress
    ) {
        return createInternal(
                buyerId, List.of(listingId), requireLegacyAddress(shippingAddress), (short) 1, acceptedOfferId);
    }

    @Transactional
    public Order createSingle(
            UUID buyerId,
            UUID listingId,
            UUID acceptedOfferId,
            ShippingAddressSnapshot shippingAddress
    ) {
        return createInternal(
                buyerId, List.of(listingId), shippingAddressCodec.encode(shippingAddress), (short) 2, acceptedOfferId);
    }

    private Order createInternal(
            UUID buyerId,
            List<UUID> requestedListingIds,
            String serializedShippingAddress,
            short shippingAddressSchemaVersion,
            UUID acceptedOfferId
    ) {
        checkout.requireOpen();
        List<UUID> listingIds = normalizeListingIds(requestedListingIds);
        List<ListingSnapshot> listings = listingReservationPort.lockAvailable(buyerId, listingIds);
        UUID sellerId = listings.getFirst().sellerId();
        access.requireOpen(buyerId,sellerId);
        sellers.requireReady(sellerId);
        if (listings.stream().anyMatch(listing -> !sellerId.equals(listing.sellerId()))) {
            throw new IllegalArgumentException("A grouped order may contain listings from only one seller");
        }
        SensitiveDataCipher.EncryptedValue address = sensitiveDataCipher.encrypt(serializedShippingAddress);
        Instant now = clock.instant();
        // lockAvailable already holds both participant rows in stable order until commit.
        if (orderRepository.coolingDown(buyerId,now.minusSeconds(7200),now.minusSeconds(3600),now))
            throw new BusinessException(ErrorCode.RESERVATION_COOLDOWN);
        if (orderRepository.atReservationLimit(buyerId,sellerId))
            throw new BusinessException(ErrorCode.RESERVATION_LIMIT_EXCEEDED);
        Long acceptedPrice = acceptedOfferId == null
                ? null
                : acceptedOfferPort.quote(acceptedOfferId, buyerId, listings.getFirst().id());
        List<OrderItemDraft> drafts = listings.stream()
                .map(listing -> new OrderItemDraft(
                        listing.id(), listing.cardVariantId(), listing.title(),
                        acceptedPrice == null ? listing.price() : Math.min(listing.price(), acceptedPrice),
                        listing.shippingFee(),
                        acceptedOfferId,
                        listing.cardCondition(),
                        listing.primaryImageStorageKey(), listing.grading(), listing.language(), listing.englishVariantId()))
                .toList();
        Order order = Order.create(
                buyerId, sellerId, drafts, address.ciphertext(), address.keyVersion(),
                shippingAddressSchemaVersion, now);
        if (acceptedOfferId != null) order.getItems().getFirst().snapshotListPrice(listings.getFirst().price());
        order.snapshotFee(feesWaived() ? 0 : 500);
        orderRepository.saveAndFlush(order);
        listingReservationPort.reserveAll(listingIds, order.getId(), order.getReservationExpiresAt());
        purchasedCartCleanupPort.removePurchasedListings(buyerId, listingIds);
        return order;
    }

    @Transactional(readOnly = true)
    public Order getForParticipant(UUID actorId, UUID orderId) {
        Order order = get(orderId);
        if (!order.getBuyerId().equals(actorId) && !order.getSellerId().equals(actorId)) {
            throw new SecurityException("Only order participants may view an order");
        }
        order.getItems().size();
        return order;
    }

    @Transactional(readOnly = true)
    public OrderDetail getDetailForParticipant(UUID actorId, UUID orderId) {
        Order order = getForParticipant(actorId, orderId);
        boolean buyer = order.getBuyerId().equals(actorId);
        boolean sellerAfterPayment = order.getSellerId().equals(actorId)
                && switch (order.getStatus()) {
                    case PAID, SHIPPED, DELIVERED -> true;
                    default -> false;
                };
        String legacyShippingAddress = null;
        ShippingAddressSnapshot shippingAddress = null;
        if (buyer || sellerAfterPayment) {
            String plaintext = sensitiveDataCipher.decrypt(new SensitiveDataCipher.EncryptedValue(
                    order.getShippingAddressCiphertext(),
                    order.getShippingAddressKeyVersion()
            ));
            if (order.getShippingAddressSchemaVersion() == 2) {
                shippingAddress = shippingAddressCodec.decode(plaintext);
            } else {
                legacyShippingAddress = plaintext;
            }
        }
        return new OrderDetail(
                order, legacyShippingAddress, shippingAddress,
                orderDeliveryProjectionPort.findByOrderId(orderId).orElse(null));
    }

    @Transactional(readOnly=true)
    public List<Order> history(UUID user,boolean sales,OrderStatus status,int page,int size) {
        if(page<0||size<1||size>100) throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        var request=PageRequest.of(page,size);
        return sales?orderRepository.findBySellerIdAndStatusOrderByCreatedAtDescIdDesc(user,status,request):
                orderRepository.findByBuyerIdAndStatusOrderByCreatedAtDescIdDesc(user,status,request);
    }

    @Transactional
    public void memo(UUID buyer,UUID orderId,String memo) {
        Order order=lock(orderId);
        order.requireBuyer(buyer);
        if(order.getStatus()!=OrderStatus.PAID || order.getShippingAddressSchemaVersion()!=2 || order.isDisputeOpen())
            throw new BusinessException(ErrorCode.CONFLICT);
        var old=shippingAddressCodec.decode(sensitiveDataCipher.decrypt(new SensitiveDataCipher.EncryptedValue(
                order.getShippingAddressCiphertext(),order.getShippingAddressKeyVersion())));
        var changed=new ShippingAddressSnapshot(old.recipientName(),old.phoneNumber(),old.postalCode(),
                old.addressLine1(),old.addressLine2(),memo);
        var encrypted=sensitiveDataCipher.encrypt(shippingAddressCodec.encode(changed));
        order.updateMemoCiphertext(encrypted.ciphertext(),encrypted.keyVersion(),clock.instant());
    }

    @Transactional
    public void cancel(UUID buyerId, UUID orderId) {
        Order order = lock(orderId);
        order.requireBuyer(buyerId);
        if (order.isPaymentInFlight()) throw new BusinessException(ErrorCode.PAYMENT_IN_PROGRESS);
        if (checkout.blocked()) order.markBlocked("CHECKOUT_DISABLED");
        else if(orderRepository.hasIneligibleItems(orderId)) order.markBlocked("SELLER_NOT_READY");
        order.cancelByBuyer(buyerId, clock.instant());
        listingReservationPort.releaseOwned(listingIds(order), order.getId());
    }

    @Transactional(readOnly = true)
    public List<Order> purchases(UUID buyerId, int page, int size) {
        return orderRepository.findByBuyerIdOrderByCreatedAtDesc(buyerId, PageRequest.of(page, size));
    }

    @Transactional(readOnly = true)
    public List<Order> sales(UUID sellerId, int page, int size) {
        return orderRepository.findBySellerIdOrderByCreatedAtDesc(sellerId, PageRequest.of(page, size));
    }

    private Order get(UUID id) {
        return orderRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + id));
    }

    private Order lock(UUID id) {
        return orderRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + id));
    }

    private static List<UUID> normalizeListingIds(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new IllegalArgumentException("At least one listing is required");
        }
        List<UUID> normalized = ids.stream().distinct().sorted(Comparator.naturalOrder()).toList();
        if (normalized.size() != ids.size()) {
            throw new IllegalArgumentException("Duplicate listings are not allowed");
        }
        return normalized;
    }

    public static List<UUID> listingIds(Order order) {
        return order.getItems().stream().map(item -> item.getListingId()).toList();
    }

    private static String requireLegacyAddress(String value) {
        if (value == null || value.isBlank() || value.length() > 2000) {
            throw new IllegalArgumentException("shippingAddress is required and must be at most 2000 characters");
        }
        return value.trim();
    }

    public boolean feesWaived() {
        return feeWaived && (waiverEnd==null || waiverEnd.isBlank() || !java.time.LocalDate.now(clock.withZone(
                java.time.ZoneId.of("Asia/Seoul"))).isAfter(java.time.LocalDate.parse(waiverEnd)));
    }

    public record OrderDetail(
            Order order,
            String legacyShippingAddress,
            ShippingAddressSnapshot shippingAddress,
            OrderDeliveryProjectionPort.DeliveryProjection deliveryProjection
    ) {
    }
}
