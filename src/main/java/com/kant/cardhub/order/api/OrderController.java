package com.kant.cardhub.order.api;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.security.CurrentUserId;
import com.kant.cardhub.order.application.OrderApplicationService;
import com.kant.cardhub.order.application.OrderConfirmationService;
import com.kant.cardhub.order.application.port.OrderDeliveryProjectionPort;
import com.kant.cardhub.shipment.domain.Shipment;
import com.kant.cardhub.order.domain.Order;
import com.kant.cardhub.order.domain.OrderItem;
import com.kant.cardhub.order.domain.OrderStatus;
import com.kant.cardhub.order.domain.ShippingAddressSnapshot;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import com.kant.cardhub.order.application.OrderCaseRead;
import com.kant.cardhub.catalog.application.CatalogService;
import com.kant.cardhub.catalog.application.CatalogView;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Orders", description = "동일 판매자 단일·묶음 주문과 구매확정 API")
public class OrderController {

    private final OrderApplicationService orderService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.kant.cardhub.mobile.MobileCheckout checkoutRequests;
    private final OrderCaseRead cases;
    private final CatalogService catalog;
    private final com.kant.cardhub.shipment.infrastructure.ShipmentRepository shipments;
    private final com.kant.cardhub.order.infrastructure.OrderRepository orders;
    private final OrderDeliveryProjectionPort deliveries;
    private final com.kant.cardhub.storage.application.ObjectStoragePort storage;
    private final OrderConfirmationService confirmationService;

    private final com.kant.cardhub.review.infrastructure.ReviewRepository reviews;

    public OrderController(OrderApplicationService orderService, OrderConfirmationService confirmationService,
                           com.kant.cardhub.review.infrastructure.ReviewRepository reviews,OrderCaseRead cases,
                           com.kant.cardhub.order.infrastructure.OrderRepository orders,OrderDeliveryProjectionPort deliveries,
                           com.kant.cardhub.storage.application.ObjectStoragePort storage,
                           com.kant.cardhub.shipment.infrastructure.ShipmentRepository shipments, CatalogService catalog) {
        this.catalog=catalog;
        this.shipments=shipments;
        this.cases=cases;
        this.orders=orders;
        this.deliveries=deliveries;
        this.storage=storage;
        this.reviews = reviews;
        this.orderService = orderService;
        this.confirmationService = confirmationService;
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
            summary = "단일 매물 주문 생성",
            description = "매물을 10분간 원자적으로 예약합니다. shippingAddressSnapshot과 legacy shippingAddress 중 "
                    + "정확히 하나만 전달해야 합니다. 수락된 제안은 단일 주문에서만 사용할 수 있습니다.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(
                            responseCode = "201", description = "주문 및 매물 예약 생성", useReturnTypeSchema = true),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "주소 XOR 또는 요청 형식 검증 실패"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "매물 또는 제안을 찾을 수 없음"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "매물이 이미 예약되었거나 판매됨"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "422", description = "제안 사용 조건 또는 주문 정책 위반")
            }
    )
    public ApiResponse<OrderResponse> createSingle(
            @CurrentUserId UUID buyerId,
            @Valid @RequestBody SingleOrderRequest request,
            @org.springframework.web.bind.annotation.RequestHeader(name="Idempotency-Key",required=false) String key
    ) {
        Order order = checkoutRequests.create(buyerId,key,request,() -> request.usesStructuredAddress()
                ? orderService.createSingle(
                        buyerId, request.listingId(), request.offerId(), request.shippingAddressSnapshot().toDomain())
                : orderService.createSingle(
                        buyerId, request.listingId(), request.offerId(), request.shippingAddress()));
        return ApiResponse.success(created(order));
    }

    @PostMapping("/orders/group")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
            summary = "동일 판매자 묶음 주문 생성",
            description = "같은 판매자의 매물만 하나의 주문으로 묶고 모든 매물을 원자적으로 예약합니다. "
                    + "shippingAddressSnapshot과 legacy shippingAddress 중 정확히 하나만 전달해야 합니다.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(
                            responseCode = "201", description = "묶음 주문 및 전체 예약 생성", useReturnTypeSchema = true),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "주소 XOR, 중복 항목 또는 요청 형식 검증 실패"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "하나 이상의 매물을 찾을 수 없음"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "하나 이상의 매물을 예약할 수 없음"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "422", description = "판매자가 서로 다르거나 주문 정책 위반")
            }
    )
    public ApiResponse<OrderResponse> createGroup(
            @CurrentUserId UUID buyerId,
            @Valid @RequestBody GroupOrderRequest request,
            @org.springframework.web.bind.annotation.RequestHeader(name="Idempotency-Key",required=false) String key
    ) {
        return ApiResponse.success(created(checkoutRequests.create(buyerId,key,request,() ->
                request.usesStructuredAddress()
                        ? orderService.create(buyerId, request.listingIds(), request.shippingAddressSnapshot().toDomain())
                        : orderService.create(buyerId, request.listingIds(), request.shippingAddress()))));
    }

    private OrderResponse created(Order order) {
        return OrderResponse.from(order,null,null,null,false,cases.one(order.getId()),cards(order));
    }

    private Map<UUID,CatalogView.VariantCard> cards(Order order) {
        return catalog.cardsForVariants(order.getItems().stream().map(OrderItem::getCardVariantId).distinct().toList());
    }

    @GetMapping("/orders/{orderId}")
    @Operation(
            summary = "주문 상세 조회",
            description = "주문 참여자만 조회할 수 있습니다. fulfillmentStatus와 autoConfirmationStatus는 "
                    + "주문·배송 상태에서 계산한 화면용 파생 상태입니다.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(
                            responseCode = "200", description = "주문 상세 조회 성공", useReturnTypeSchema = true),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "주문 참여자가 아님"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "주문을 찾을 수 없음")
            }
    )
    public ApiResponse<OrderResponse> detail(@CurrentUserId UUID actorId, @PathVariable UUID orderId) {
        OrderApplicationService.OrderDetail detail = orderService.getDetailForParticipant(actorId, orderId);
        return ApiResponse.success(OrderResponse.from(
                detail.order(), detail.legacyShippingAddress(), detail.shippingAddress(),
                detail.deliveryProjection(), reviews.existsByOrderId(orderId),cases.one(orderId),cards(detail.order())));
    }

    public record AdminPhoto(UUID listingId,String url) {}
    public record AdminOrder(OrderResponse order,List<AdminPhoto> photos,String carrierCode,String trackingNumber,Instant shippedAt,Instant shipBy) {}

    @GetMapping("/admin/orders/{orderId}")
    @org.springframework.transaction.annotation.Transactional(readOnly=true)
    public ApiResponse<AdminOrder> adminOrder(@PathVariable UUID orderId) {
        var order=orders.findById(orderId).orElseThrow(()->new com.kant.cardhub.common.error.BusinessException(
                com.kant.cardhub.common.error.ErrorCode.ORDER_NOT_FOUND));
        var details=OrderResponse.from(order,null,null,deliveries.findByOrderId(orderId).orElse(null),
                reviews.existsByOrderId(orderId),cases.one(orderId),cards(order));
        var photos=order.getItems().stream().filter(item->item.getPrimaryImageStorageKey()!=null)
                .map(item->new AdminPhoto(item.getListingId(),storage.publicUrl(item.getPrimaryImageStorageKey()))).toList();
        var shipment=shipments.findByOrderId(orderId);
        return ApiResponse.success(new AdminOrder(details,photos,shipment.map(s->s.getCarrierCode()).orElse(null),
                shipment.map(s->s.getTrackingNumber()).orElse(null),shipment.map(s->s.getShippedAt()).orElse(null),order.getShipBy()));
    }

    public record Memo(@jakarta.validation.constraints.Size(max=200) String deliveryMemo) {}
    @PatchMapping("/orders/{orderId}/shipping-memo")
    public ApiResponse<Void> memo(@CurrentUserId UUID user,@PathVariable UUID orderId,@Valid @RequestBody Memo input) {
        orderService.memo(user,orderId,input.deliveryMemo());
        return ApiResponse.empty();
    }

    public ApiResponse<List<OrderSummary>> purchases(UUID buyer,int page,int size) {return purchases(buyer,page,size,null);}

    @GetMapping("/users/me/orders")
    @Operation(summary = "내 구매내역 조회", description = "현재 사용자의 구매 주문을 최신순으로 조회합니다.")
    public ApiResponse<List<OrderSummary>> purchases(
            @CurrentUserId UUID buyerId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required=false) OrderStatus status
    ) {
        return ApiResponse.success(summaries(status==null?orderService.purchases(buyerId,page,size):orderService.history(buyerId,false,status,page,size)));
    }

    @GetMapping("/users/me/sales")
    @Operation(summary = "내 판매내역 조회", description = "현재 사용자의 판매 주문을 최신순으로 조회합니다.")
    public ApiResponse<List<OrderSummary>> sales(
            @CurrentUserId UUID sellerId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required=false) OrderStatus status
    ) {
        return ApiResponse.success(summaries(status==null?orderService.sales(sellerId,page,size):orderService.history(sellerId,true,status,page,size)));
    }

    @PostMapping("/orders/{orderId}/cancel")
    @Operation(
            summary = "결제 전 주문 취소",
            description = "구매자가 PAYMENT_PENDING 주문을 취소하고 자신이 소유한 예약만 해제합니다.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "주문 취소 완료"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "주문 구매자가 아님"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "취소할 수 없는 주문 상태")
            }
    )
    public ApiResponse<Void> cancel(@CurrentUserId UUID buyerId, @PathVariable UUID orderId) {
        orderService.cancel(buyerId, orderId);
        return ApiResponse.empty();
    }

    @PostMapping("/orders/{orderId}/confirm")
    @Operation(
            summary = "구매확정",
            description = "배송 완료 주문을 구매확정하고 주문 항목별 거래 ID를 반환합니다.",
            responses = {
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(
                            responseCode = "200", description = "구매확정 및 거래 생성 완료", useReturnTypeSchema = true),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "주문 구매자가 아님"),
                    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "확정할 수 없는 주문 상태")
            }
    )
    public ApiResponse<ConfirmationResponse> confirm(@CurrentUserId UUID buyerId, @PathVariable UUID orderId) {
        return ApiResponse.success(new ConfirmationResponse(
                orderId, confirmationService.confirm(buyerId, orderId)));
    }

    @Schema(description = "단일 주문 요청. shippingAddress와 shippingAddressSnapshot 중 정확히 하나만 허용합니다.")
    public record SingleOrderRequest(
            @Schema(description = "주문할 매물 ID", example = "786d3e18-ab50-4573-acd4-012356c4fe04")
            @NotNull UUID listingId,
            @Schema(description = "수락된 제안 ID", nullable = true, example = "35530666-e730-43f4-b474-a46619c02187")
            UUID offerId,
            @Schema(
                    description = "호환용 평문 주소 입력. 신규 요청에서는 shippingAddressSnapshot을 사용합니다.",
                    deprecated = true,
                    nullable = true,
                    example = "서울특별시 중구 세종대로 110"
            ) @Size(max = 2000) String shippingAddress,
            @Schema(description = "구조화 배송지. shippingAddress와 동시에 전달할 수 없습니다.")
            @Valid ShippingAddressRequest shippingAddressSnapshot
    ) {
        @Deprecated(since = "v1", forRemoval = false)
        public SingleOrderRequest(UUID listingId, UUID offerId, String shippingAddress) {
            this(listingId, offerId, shippingAddress, null);
        }

        @AssertTrue(message = "exactly one of shippingAddress and shippingAddressSnapshot is required")
        public boolean hasExactlyOneAddress() {
            return (shippingAddress != null && !shippingAddress.isBlank()) ^ (shippingAddressSnapshot != null);
        }

        boolean usesStructuredAddress() {
            return shippingAddressSnapshot != null;
        }

    }

    @Schema(description = "묶음 주문 요청. shippingAddress와 shippingAddressSnapshot 중 정확히 하나만 허용합니다.")
    public record GroupOrderRequest(
            @Schema(description = "같은 판매자의 매물 ID 목록", example = "[\"786d3e18-ab50-4573-acd4-012356c4fe04\"]")
            @NotEmpty @Size(max = 50) List<@NotNull UUID> listingIds,
            @Schema(
                    description = "호환용 평문 주소 입력. 신규 요청에서는 shippingAddressSnapshot을 사용합니다.",
                    deprecated = true,
                    nullable = true,
                    example = "서울특별시 중구 세종대로 110"
            ) @Size(max = 2000) String shippingAddress,
            @Schema(description = "구조화 배송지. shippingAddress와 동시에 전달할 수 없습니다.")
            @Valid ShippingAddressRequest shippingAddressSnapshot
    ) {
        @Deprecated(since = "v1", forRemoval = false)
        public GroupOrderRequest(List<UUID> listingIds, String shippingAddress) {
            this(listingIds, shippingAddress, null);
        }

        @AssertTrue(message = "exactly one of shippingAddress and shippingAddressSnapshot is required")
        public boolean hasExactlyOneAddress() {
            return (shippingAddress != null && !shippingAddress.isBlank()) ^ (shippingAddressSnapshot != null);
        }

        boolean usesStructuredAddress() {
            return shippingAddressSnapshot != null;
        }
    }

    public record ShippingAddressRequest(
            @Schema(description = "수령인 이름", example = "홍길동")
            @NotBlank @Size(max = 100) String recipientName,
            @Schema(description = "수령인 연락처", example = "010-1234-5678")
            @NotBlank @Size(max = 30) String phoneNumber,
            @Schema(description = "우편번호", example = "04524")
            @NotBlank @Size(max = 20) String postalCode,
            @Schema(description = "기본 주소", example = "서울특별시 중구 세종대로 110")
            @NotBlank @Size(max = 500) String addressLine1,
            @Schema(description = "상세 주소", nullable = true, example = "10층")
            @Size(max = 500) String addressLine2,
            @Size(max = 200) String deliveryMemo
    ) {
        public ShippingAddressSnapshot toDomain() {
            return new ShippingAddressSnapshot(
                    recipientName, phoneNumber, postalCode, addressLine1, addressLine2, deliveryMemo);
        }
    }

    public record ConfirmationResponse(UUID orderId, List<UUID> tradeIds) {
    }

    public record OrderItemResponse(
            UUID id,
            UUID listingId,
            UUID cardVariantId,
            String listingTitle,
            long price,
            UUID sourceOfferId,
            Long listPrice,
            String cardCondition,
            long shippingFee,
            String primaryImageStorageKey,
            String language, UUID englishVariantId, com.kant.cardhub.listing.domain.Grading grading,
            CatalogView.VariantCard card,Instant returnedAt
    ) {
        static OrderItemResponse from(OrderItem item, CatalogView.VariantCard card) {
            return new OrderItemResponse(
                    item.getId(), item.getListingId(), item.getCardVariantId(),
                    item.getListingTitle(), item.getUnitPrice(), item.getSourceOfferId(), item.getListPrice(),
                    item.getCardConditionSnapshot(), item.getShippingFeeSnapshot(),
                    item.getPrimaryImageStorageKey(), item.getLanguageSnapshot(), item.getEnglishVariantSnapshot(), item.getGrading(),card,item.getReturnedAt());
        }
    }

    public record OrderResponse(
            UUID id,
            String orderNo,
            UUID buyerId,
            UUID sellerId,
            long itemSubtotal,
            long shippingFee,
            long totalAmount,
            OrderStatus status,
            Instant reservationExpiresAt,
            Instant confirmedAt,
            @Schema(
                    description = "v1 주문의 호환용 배송지. 신규 응답에서는 shippingAddressSnapshot을 사용합니다.",
                    deprecated = true,
                    nullable = true,
                    example = "서울특별시 중구 세종대로 110"
            ) String shippingAddress,
            @Schema(description = "복호화된 구조화 배송지. 주문 참여자와 주문 상태에 따라 null일 수 있습니다.")
            ShippingAddressSnapshot shippingAddressSnapshot,
            @Schema(description = "주문과 배송 상태에서 계산한 화면용 배송 진행 상태")
            FulfillmentStatus fulfillmentStatus,
            @Schema(description = "배송 완료 시각과 hold 여부에서 계산한 자동 구매확정 상태")
            AutoConfirmationStatus autoConfirmationStatus,
            @Schema(description = "예정된 자동 구매확정 시각(UTC)", nullable = true, example = "2026-09-09T03:15:00Z")
            Instant autoConfirmAt,
            @Schema(description = "자동 구매확정 사전 알림 예정 시각(UTC)", nullable = true, example = "2026-09-08T03:15:00Z")
            Instant autoConfirmNoticeAt,
            boolean paymentInFlight, Instant shipBy, int feeBps, boolean disputeOpen,
            boolean reviewed, String refundActor, String refundStatus, UUID openTicketId, String returnStatus,
            String sellerNickname, String firstItemName, int itemCount,
            List<OrderItemResponse> items,Instant createdAt,Instant approvedAt,String paymentMethod
    ) {
        static OrderResponse from(
                Order order,
                String shippingAddress,
                ShippingAddressSnapshot shippingAddressSnapshot,
                OrderDeliveryProjectionPort.DeliveryProjection deliveryProjection, boolean reviewed,OrderCaseRead.State state,
                Map<UUID,CatalogView.VariantCard> cards
        ) {
            FulfillmentStatus fulfillmentStatus = FulfillmentStatus.from(order.getStatus(), deliveryProjection);
            AutoConfirmationStatus autoStatus = order.isDisputeOpen() ? AutoConfirmationStatus.HOLD : AutoConfirmationStatus.from(order.getStatus(), deliveryProjection);
            Instant deliveredAt = order.isDisputeOpen() || deliveryProjection == null || deliveryProjection.autoConfirmHeld()
                    ? null : deliveryProjection.deliveredAt();
            Instant notice=deliveredAt==null?null:deliveryProjection.noticeSentAt();
            Instant due=deliveredAt==null?null:deliveredAt.plus(Shipment.AUTO_CONFIRM_DELAY);
            if (notice!=null && due.isBefore(notice.plusSeconds(86400))) due=notice.plusSeconds(86400);
            return new OrderResponse(
                    order.getId(), order.getOrderNo(), order.getBuyerId(), order.getSellerId(), order.getItemSubtotal(),
                    order.getShippingFee(), order.getTotalAmount(), order.getStatus(),
                    order.getReservationExpiresAt(), order.getConfirmedAt(),
                    shippingAddress, shippingAddressSnapshot,
                    fulfillmentStatus, autoStatus,
                    due,
                    deliveredAt == null ? null : deliveredAt.plus(Shipment.AUTO_CONFIRM_NOTICE_DELAY),
                    order.isPaymentInFlight(), order.getShipBy(), order.getFeeBps(), order.isDisputeOpen(), reviewed,
                    order.getRefundActor(),state.refundStatus(),state.openTicketId(),state.returnStatus(),
                    state.sellerNickname(),state.firstItemName(),state.itemCount(),
                    order.getItems().stream().map(item->OrderItemResponse.from(item,cards.get(item.getCardVariantId()))).toList(),order.getCreatedAt(),state.approvedAt(),state.paymentMethod());
        }
    }

    public enum FulfillmentStatus {
        NOT_STARTED,
        PREPARING,
        SHIPPED,
        DELIVERED;

        static FulfillmentStatus from(
                OrderStatus status,
                OrderDeliveryProjectionPort.DeliveryProjection deliveryProjection
        ) {
            if (deliveryProjection != null) {
                return switch (deliveryProjection.shipmentStatus()) {
                    case "DELIVERED" -> DELIVERED;
                    case "READY", "IN_TRANSIT", "EXCEPTION" -> SHIPPED;
                    default -> PREPARING;
                };
            }
            return switch (status) {
                case PAID, REFUND_REQUESTED -> PREPARING;
                case SHIPPED -> SHIPPED;
                case DELIVERED, CONFIRMED -> DELIVERED;
                default -> NOT_STARTED;
            };
        }
    }

    public enum AutoConfirmationStatus {
        NONE,
        SCHEDULED,
        HOLD,
        COMPLETED;

        static AutoConfirmationStatus from(
                OrderStatus status,
                OrderDeliveryProjectionPort.DeliveryProjection projection
        ) {
            if (status == OrderStatus.CONFIRMED) {
                return COMPLETED;
            }
            if (projection == null || projection.deliveredAt() == null) {
                return NONE;
            }
            return projection.autoConfirmHeld() ? HOLD : SCHEDULED;
        }
    }

    private List<OrderSummary> summaries(List<Order> page) {
        var states=cases.get(page.stream().map(Order::getId).toList());
        return page.stream().map(order->OrderSummary.from(order,states.getOrDefault(order.getId(),OrderCaseRead.EMPTY))).toList();
    }

    public record OrderSummary(
            UUID id,
            String orderNo,
            UUID buyerId,
            UUID sellerId,
            long totalAmount,
            OrderStatus status,
            Instant createdAt, String refundActor, String refundStatus, UUID openTicketId, String returnStatus,
            String sellerNickname, String firstItemName, int itemCount,Instant shipBy,boolean reviewed
    ) {
        static OrderSummary from(Order order,OrderCaseRead.State state) {
            return new OrderSummary(
                    order.getId(), order.getOrderNo(), order.getBuyerId(), order.getSellerId(),
                    order.getTotalAmount(), order.getStatus(), order.getCreatedAt(),
                    order.getRefundActor(),state.refundStatus(),state.openTicketId(),state.returnStatus(),
                    state.sellerNickname(),state.firstItemName(),state.itemCount(),order.getShipBy(),state.reviewed());
        }
    }
}
