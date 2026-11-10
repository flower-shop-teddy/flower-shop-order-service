package com.flowershop.order;

import com.flowershop.common.error.BusinessException;
import com.flowershop.order.client.CatalogClient;
import com.flowershop.order.client.CustomerClient;
import com.flowershop.order.client.InventoryClient;
import com.flowershop.order.client.PaymentClient;
import com.flowershop.order.domain.PaymentOption;
import com.flowershop.order.domain.CustomerOrder;
import com.flowershop.order.domain.DeliverySlot;
import com.flowershop.order.error.OrderErrorCode;
import com.flowershop.order.service.OrderLifecycleService;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willDoNothing;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Test tích hợp với Postgres thật (Testcontainers), cần Docker đang chạy.
 * catalog / customer / inventory thay bằng mock: test kiểm tra order-service phản ứng đúng với từng kết quả
 * của service khác (thành công, hết hàng, không phản hồi...). Job tắt, test gọi thẳng service.
 */
@SpringBootTest(properties = {
        "DB_URL=jdbc:postgresql://unused:5432/unused",
        "DB_USERNAME=unused",
        "DB_PASSWORD=unused",
        "ORDER_SERVICE_CLIENT_SECRET=unused-in-tests",
        "SHOP_SUPPORT_PHONE=0901234567",
        "eureka.client.enabled=false",
        "order.jobs.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers
class OrderApiIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final AtomicInteger SEQ = new AtomicInteger(1000);
    private static final BigDecimal PRICE = new BigDecimal("350000");

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    OrderLifecycleService lifecycle;

    @MockitoBean
    CatalogClient catalog;

    @MockitoBean
    CustomerClient customers;

    @MockitoBean
    PaymentClient payments;

    @MockitoBean
    InventoryClient inventory;

    /** Mỗi test một khách riêng: test không thấy đơn của nhau. */
    private long customerId;

    @BeforeEach
    void defaults() {
        reset(catalog, customers, inventory, payments);
        given(payments.cancel(anyString(), any(), anyBoolean())).willReturn(new PaymentClient.CancelResult("CANCELLED", null, null));
        customerId = SEQ.incrementAndGet();
        given(catalog.getActive(anyString())).willAnswer(inv -> {
            String sku = inv.getArgument(0);
            return new CatalogClient.Product(sku, "Hoa " + sku, PRICE, "VND");
        });
        given(customers.findAddress(anyLong(), anyLong())).willReturn(new CustomerOrder.Recipient(
                "Trần Văn Bình", "0987654321", "12 Lý Thường Kiệt", "Phường Cửa Nam", "Hà Nội", "Gọi trước"));
    }

    // ---------------------------------------------------------------- tokens giả (bỏ qua chữ ký)

    private RequestPostProcessor customer() {
        return customer(customerId);
    }

    private static RequestPostProcessor customer(long id) {
        return jwt().jwt(j -> j.subject("customer-" + id).claim("user_type", "CUSTOMER").claim("customer_id", id));
    }

    private static RequestPostProcessor staff() {
        return jwt().jwt(j -> j.subject("staff-uuid").claim("user_type", "STAFF"))
                .authorities(new SimpleGrantedAuthority("order:read"), new SimpleGrantedAuthority("order:manage"));
    }

    // ---------------------------------------------------------------- đặt đơn

    @Test
    void place_snapshotsPriceAndAddress_andReservesUntilEndOfDeliverySlot() throws Exception {
        LocalDate tomorrow = tomorrow();
        String body = place(key(), Map.of("ROSE-RED-10", 2), tomorrow, DeliverySlot.AFTERNOON)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.orderCode").value(org.hamcrest.Matchers.matchesPattern("DH_\\d{7}")))
                .andExpect(jsonPath("$.data.status").value("AWAITING_PAYMENT"))
                .andExpect(jsonPath("$.data.paymentOption").value("DEPOSIT"))
                .andExpect(jsonPath("$.data.amountDueNow").value(219000))   // 30% của 730.000
                .andExpect(jsonPath("$.data.paymentDeadline").exists())
                .andExpect(jsonPath("$.data.items[0].unitPrice").value(350000))
                .andExpect(jsonPath("$.data.items[0].lineTotal").value(700000))
                .andExpect(jsonPath("$.data.subtotal").value(700000))
                .andExpect(jsonPath("$.data.shippingFee").value(30000))
                .andExpect(jsonPath("$.data.total").value(730000))
                .andExpect(jsonPath("$.data.recipient.name").value("Trần Văn Bình"))
                .andExpect(jsonPath("$.data.customerId").value(customerId))
                .andReturn().getResponse().getContentAsString();
        String code = JsonPath.read(body, "$.data.orderCode");

        Instant slotEnd = DeliverySlot.AFTERNOON.endOn(tomorrow).toInstant();
        // Giữ hàng 85 phút (15 chờ cọc + 60 chờ xác nhận + 10 dự phòng), hoa phải còn hạn tới 17:00 ngày giao
        verify(inventory).reserve(eq(code), eq(Map.of("ROSE-RED-10", 2)), eq(85), eq(slotEnd));
        verify(payments).create(eq(code), eq(customerId), eq(PaymentOption.DEPOSIT), eq(new BigDecimal("219000")),
                eq("VND"), any());
        verify(customers).findAddress(customerId, 7L);
    }

    @Test
    void place_sameKeySamePayload_returnsSameOrder_differentPayloadIsRejected() throws Exception {
        String key = key();
        String first = code(place(key, Map.of("LILY-01", 1), tomorrow(), DeliverySlot.MORNING)
                .andExpect(status().isCreated()));

        place(key, Map.of("LILY-01", 1), tomorrow(), DeliverySlot.MORNING)
                .andExpect(status().isOk())   // 200: đơn cũ
                .andExpect(jsonPath("$.data.orderCode").value(first));
        verify(inventory, times(1)).reserve(anyString(), any(), anyInt(), any());

        place(key, Map.of("LILY-01", 3), tomorrow(), DeliverySlot.MORNING)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("ORD-422-001"));
    }

    @Test
    void place_outOfStock_compensates_andSameKeyCanRetryLater() throws Exception {
        String key = key();
        willThrow(new BusinessException(OrderErrorCode.OUT_OF_STOCK))
                .given(inventory).reserve(anyString(), any(), anyInt(), any());

        place(key, Map.of("TULIP-01", 5), tomorrow(), DeliverySlot.EVENING)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORD-409-001"));
        verify(inventory).release(anyString());   // bù trừ (idempotent, phiếu không có thì inventory bỏ qua)
        assertThat(countOrders()).isZero();

        // Kho có hàng trở lại: bấm lại với CÙNG key thì đặt được (key đã được trả lại)
        willDoNothing().given(inventory).reserve(anyString(), any(), anyInt(), any());
        place(key, Map.of("TULIP-01", 5), tomorrow(), DeliverySlot.EVENING).andExpect(status().isCreated());
    }

    @Test
    void place_inventoryUnavailable_compensates_andReturns503() throws Exception {
        willThrow(new BusinessException(OrderErrorCode.DEPENDENCY_UNAVAILABLE))
                .given(inventory).reserve(anyString(), any(), anyInt(), any());

        place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ORD-503-001"));
        verify(inventory).release(anyString());   // timeout: không biết đã giữ chưa, nhả cho chắc
        assertThat(countOrders()).isZero();
    }

    @Test
    void place_unavailableProduct_stopsBeforeReservingStock() throws Exception {
        given(catalog.getActive("OLD-SKU")).willThrow(new BusinessException(OrderErrorCode.PRODUCT_UNAVAILABLE));

        place(key(), Map.of("OLD-SKU", 1), tomorrow(), DeliverySlot.MORNING)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("ORD-422-002"));
        verify(inventory, never()).reserve(anyString(), any(), anyInt(), any());
        verify(inventory, never()).release(anyString());
    }

    @Test
    void place_validatesKeyDeliveryTimeAndCaller() throws Exception {
        place(null, Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ORD-400-001"));

        place(key(), Map.of("ROSE-RED-10", 1), LocalDate.now(DeliverySlot.SHOP_ZONE).minusDays(1), DeliverySlot.MORNING)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ORD-400-002"));

        place(key(), Map.of("ROSE-RED-10", 1), LocalDate.now(DeliverySlot.SHOP_ZONE).plusDays(30), DeliverySlot.MORNING)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Chỉ nhận đặt trước tối đa 7 ngày"));

        // Nhân viên không đặt đơn qua API /me (không có customer_id trong token)
        mockMvc.perform(post("/api/v1/orders/me").with(staff()).header("Idempotency-Key", key())
                        .contentType(APPLICATION_JSON).content(placeJson(Map.of("ROSE-RED-10", 1), tomorrow(),
                                DeliverySlot.MORNING)))
                .andExpect(status().isForbidden());
    }

    @Test
    void place_acceptsLongestAddressThatAddressBookAllows() throws Exception {
        // Sổ địa chỉ cho phép tên người nhận 150 ký tự, ghi chú 500 ký tự: bản chụp trong đơn phải chứa được
        given(customers.findAddress(anyLong(), anyLong())).willReturn(new CustomerOrder.Recipient(
                "N".repeat(150), "0987654321", "A".repeat(255), "W".repeat(100), "P".repeat(100), "G".repeat(500)));

        place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.recipient.name").value("N".repeat(150)));
    }

    // ---------------------------------------------------------------- khách chỉ thấy đơn của mình

    @Test
    void customer_seesOnlyOwnOrders() throws Exception {
        String code = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING));
        long stranger = SEQ.incrementAndGet();

        mockMvc.perform(get("/api/v1/orders/me/" + code).with(customer())).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/orders/me/" + code).with(customer(stranger)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORD-404-001"));
        mockMvc.perform(post("/api/v1/orders/me/" + code + "/cancel").with(customer(stranger)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/orders/me").with(customer(stranger)))
                .andExpect(jsonPath("$.data.totalElements").value(0));
        // Khách không gọi được API nhân viên
        mockMvc.perform(get("/api/v1/orders").with(customer())).andExpect(status().isForbidden());
    }

    // ---------------------------------------------------------------- vòng đời đơn

    @Test
    void fullLifecycle_withHistory_andNoDoubleStep() throws Exception {
        String code = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING));

        staffAction(code, "confirm")   // chưa nhận cọc: không xác nhận được
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORD-409-007"));
        pay(code).andExpect(jsonPath("$.data.status").value("PENDING"));
        staffAction(code, "confirm").andExpect(jsonPath("$.data.status").value("CONFIRMED"));
        verify(inventory).confirm(code);
        staffAction(code, "prepare").andExpect(jsonPath("$.data.status").value("PREPARING"));
        staffAction(code, "prepare")   // bấm hai lần: không nhảy sang DELIVERING
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORD-409-003"));
        mockMvc.perform(post("/api/v1/orders/me/" + code + "/cancel").with(customer()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORD-409-004"));   // đã cắm hoa: không hủy được
        staffAction(code, "ship").andExpect(jsonPath("$.data.status").value("DELIVERING"));
        staffAction(code, "complete")
                .andExpect(jsonPath("$.data.status").value("DELIVERED"))
                .andExpect(jsonPath("$.data.deliveredAt").exists());

        mockMvc.perform(get("/api/v1/orders/" + code + "/history").with(staff()))
                .andExpect(jsonPath("$.data.length()").value(6))
                .andExpect(jsonPath("$.data[0].to").value("AWAITING_PAYMENT"))
                .andExpect(jsonPath("$.data[0].actor").value("customer-" + customerId))
                .andExpect(jsonPath("$.data[1].to").value("PENDING"))
                .andExpect(jsonPath("$.data[1].actor").value("payment-service"))
                .andExpect(jsonPath("$.data[2].to").value("CONFIRMED"))
                .andExpect(jsonPath("$.data[2].actor").value("staff-uuid"))
                .andExpect(jsonPath("$.data[5].to").value("DELIVERED"));
    }

    @Test
    void confirm_afterHoldExpired_cancelsOrder() throws Exception {
        String code = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING));
        pay(code);
        willThrow(new BusinessException(OrderErrorCode.HOLD_EXPIRED)).given(inventory).confirm(code);

        staffAction(code, "confirm")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORD-409-005"));
        mockMvc.perform(get("/api/v1/orders/" + code).with(staff()))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));
        verify(inventory).release(code);
    }

    @Test
    void cancel_releasesStock_andRetriesWhenInventoryWasDown() throws Exception {
        String code = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING));
        willThrow(new BusinessException(OrderErrorCode.DEPENDENCY_UNAVAILABLE)).given(inventory).release(code);

        // Inventory đang lỗi: đơn VẪN hủy được (khách không phải đợi), hàng nhả sau
        mockMvc.perform(post("/api/v1/orders/me/" + code + "/cancel").with(customer())
                        .contentType(APPLICATION_JSON).content("{\"reason\":\"Đổi ý\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.cancelReason").value("Đổi ý"));
        assertThat(stockReleased(code)).isFalse();

        // Inventory hoạt động lại: job nhả hàng
        willDoNothing().given(inventory).release(code);
        lifecycle.retryAfterCancel();
        assertThat(stockReleased(code)).isTrue();
    }

    @Test
    void expiryJob_cancelsOnlyOverduePending_andReleasesStock() throws Exception {
        String pending = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING));
        String confirmed = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.EVENING));
        pay(pending);
        pay(confirmed);
        staffAction(confirmed, "confirm");

        lifecycle.expireOverduePending(Instant.now().plus(Duration.ofHours(2)));

        mockMvc.perform(get("/api/v1/orders/" + pending).with(staff()))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.cancelReason").value("Quá hạn xác nhận, hệ thống tự hủy"));
        mockMvc.perform(get("/api/v1/orders/" + confirmed).with(staff()))
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"));
        verify(inventory).release(pending);
        assertThat(stockReleased(pending)).isTrue();
        mockMvc.perform(get("/api/v1/orders/" + pending + "/history").with(staff()))
                .andExpect(jsonPath("$.data[2].actor").value("system"));
        // Đã cọc mà shop không xác nhận kịp: lỗi phía shop -> payment hoàn cọc
        verify(payments).cancel(pending, PaymentClient.CancelReason.SHOP_CANCELLED, true);
    }

    // ---------------------------------------------------------------- đặt cọc

    @Test
    void depositAmount_isPercentRoundedUpToThousand_andFullIsTotal() {
        assertThat(PaymentOption.DEPOSIT.amountDueNow(new BigDecimal("730000"), 30)).isEqualByComparingTo("219000");
        assertThat(PaymentOption.DEPOSIT.amountDueNow(new BigDecimal("380000"), 30)).isEqualByComparingTo("114000");
        assertThat(PaymentOption.DEPOSIT.amountDueNow(new BigDecimal("381000"), 30)).isEqualByComparingTo("115000");
        assertThat(PaymentOption.DEPOSIT.amountDueNow(new BigDecimal("1000"), 100)).isEqualByComparingTo("1000");
        assertThat(PaymentOption.FULL.amountDueNow(new BigDecimal("730000"), 30)).isEqualByComparingTo("730000");
        // Tổng đơn tính từ giá NUMERIC(19,4): kết quả vẫn phải là số nguyên đồng
        assertThat(PaymentOption.FULL.amountDueNow(new BigDecimal("730000.0000"), 30).scale()).isZero();
        assertThat(PaymentOption.DEPOSIT.amountDueNow(new BigDecimal("730000.0000"), 30).scale()).isZero();
    }

    @Test
    void place_fullPayment_asksForWholeTotal() throws Exception {
        mockMvc.perform(post("/api/v1/orders/me").with(customer()).header("Idempotency-Key", key())
                        .contentType(APPLICATION_JSON)
                        .content(placeJson(Map.of("ROSE-RED-10", 2), tomorrow(), DeliverySlot.MORNING)
                                .replace("}", ",\"paymentOption\":\"FULL\"}")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.paymentOption").value("FULL"))
                .andExpect(jsonPath("$.data.amountDueNow").value(730000));
        // Gửi sang payment-service phải là số nguyên đồng (scale 0): payment-service từ chối 730000.0000
        verify(payments).create(anyString(), anyLong(), eq(PaymentOption.FULL),
                org.mockito.ArgumentMatchers.argThat(a -> a.scale() == 0 && a.compareTo(new BigDecimal("730000")) == 0),
                eq("VND"), any());
    }

    @Test
    void place_paymentServiceDown_compensatesStockAndPayment() throws Exception {
        willThrow(new BusinessException(OrderErrorCode.DEPENDENCY_UNAVAILABLE))
                .given(payments).create(anyString(), anyLong(), any(), any(), anyString(), any());

        place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING)
                .andExpect(status().isServiceUnavailable());
        verify(inventory).release(anyString());
        verify(payments).cancel(anyString(), eq(PaymentClient.CancelReason.EXPIRED), eq(false));
        assertThat(countOrders()).isZero();
    }

    @Test
    void paymentReceived_isIdempotent_andRejectedForCancelledOrder() throws Exception {
        String code = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING));
        pay(code).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.paidAmount").value(114000));
        pay(code).andExpect(status().isOk());   // outbox gửi lại
        mockMvc.perform(get("/api/v1/orders/" + code + "/history").with(staff()))
                .andExpect(jsonPath("$.data.length()").value(2));

        String cancelled = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING));
        mockMvc.perform(post("/api/v1/orders/me/" + cancelled + "/cancel").with(customer())).andExpect(status().isOk());
        pay(cancelled).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORD-409-006"));

        // Chỉ payment-service gọi được
        mockMvc.perform(post("/internal/v1/orders/" + code + "/payment-received").with(customer())
                .contentType(APPLICATION_JSON).content(paidJson())).andExpect(status().isForbidden());
    }

    @Test
    void expiredDeposit_cancelsOrder_unlessMoneyJustArrived() throws Exception {
        String unpaid = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING));
        String justPaid = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.EVENING));
        given(payments.cancel(justPaid, PaymentClient.CancelReason.EXPIRED, false))
                .willReturn(new PaymentClient.CancelResult("PAID", new BigDecimal("114000"), Instant.now()));

        lifecycle.expireAwaitingPayment(Instant.now().plus(Duration.ofMinutes(20)));

        mockMvc.perform(get("/api/v1/orders/" + unpaid).with(staff()))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.cancelReason").value("Quá hạn đặt cọc, hệ thống tự hủy"))
                .andExpect(jsonPath("$.data.depositOutcome").value("NONE"));
        verify(inventory).release(unpaid);
        // payment-service (trọng tài về tiền) nói tiền đã tới: đơn tiếp tục
        mockMvc.perform(get("/api/v1/orders/" + justPaid).with(staff()))
                .andExpect(jsonPath("$.data.status").value("PENDING"));
    }

    @Test
    void cancelAfterDeposit_customerForfeits_shopRefunds_retriedWhenPaymentDown() throws Exception {
        String byCustomer = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.MORNING));
        pay(byCustomer);
        given(payments.cancel(byCustomer, PaymentClient.CancelReason.CUSTOMER_CANCELLED, true))
                .willReturn(new PaymentClient.CancelResult("FORFEITED", new BigDecimal("114000"), Instant.now()));
        mockMvc.perform(post("/api/v1/orders/me/" + byCustomer + "/cancel").with(customer()))
                .andExpect(jsonPath("$.data.depositOutcome").value("FORFEITED"));

        String byShop = code(place(key(), Map.of("ROSE-RED-10", 1), tomorrow(), DeliverySlot.EVENING));
        pay(byShop);
        willThrow(new BusinessException(OrderErrorCode.DEPENDENCY_UNAVAILABLE))
                .given(payments).cancel(byShop, PaymentClient.CancelReason.SHOP_CANCELLED, true);
        staffAction(byShop, "cancel").andExpect(status().isOk())   // payment lỗi: đơn VẪN hủy được
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));
        assertThat(paymentSettled(byShop)).isFalse();

        reset(payments);
        given(payments.cancel(byShop, PaymentClient.CancelReason.SHOP_CANCELLED, true))
                .willReturn(new PaymentClient.CancelResult("REFUND_PENDING", new BigDecimal("114000"), Instant.now()));
        lifecycle.retryAfterCancel();
        assertThat(paymentSettled(byShop)).isTrue();
        mockMvc.perform(get("/api/v1/orders/" + byShop).with(staff()))
                .andExpect(jsonPath("$.data.depositOutcome").value("REFUND_PENDING"));
    }

    @Test
    void policy_isPublic() throws Exception {
        mockMvc.perform(get("/api/v1/orders/policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.depositPercent").value(30))
                .andExpect(jsonPath("$.data.paymentTtlMinutes").value(15))
                .andExpect(jsonPath("$.data.supportPhone").value("0901234567"));
    }

    // ---------------------------------------------------------------- helpers

    private ResultActions pay(String code) throws Exception {
        return mockMvc.perform(post("/internal/v1/orders/" + code + "/payment-received").with(paymentService())
                .contentType(APPLICATION_JSON).content(paidJson()));
    }

    private static String paidJson() {
        return "{\"paymentCode\":\"TT_0000001\",\"amount\":114000,\"paidAt\":\"%s\"}".formatted(Instant.now());
    }

    private static RequestPostProcessor paymentService() {
        return jwt().jwt(j -> j.subject("payment-service").claim("user_type", "SERVICE"))
                .authorities(new SimpleGrantedAuthority("order:payment-callback"));
    }

    private boolean paymentSettled(String code) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT payment_settled FROM customer_order WHERE order_code = ?", Boolean.class, code));
    }

    private ResultActions place(String key, Map<String, Integer> items, LocalDate date, DeliverySlot slot)
            throws Exception {
        var request = post("/api/v1/orders/me").with(customer()).contentType(APPLICATION_JSON)
                .content(placeJson(items, date, slot));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return mockMvc.perform(request);
    }

    private static String placeJson(Map<String, Integer> items, LocalDate date, DeliverySlot slot) {
        StringBuilder json = new StringBuilder("{\"addressId\":7,\"items\":[");
        items.forEach((sku, qty) -> json.append("{\"sku\":\"%s\",\"quantity\":%d},".formatted(sku, qty)));
        json.setLength(json.length() - 1);
        return json.append("],\"deliveryDate\":\"").append(date).append("\",\"deliverySlot\":\"").append(slot)
                .append("\",\"cardMessage\":\"Chúc mừng sinh nhật!\"}").toString();
    }

    private ResultActions staffAction(String code, String action) throws Exception {
        return mockMvc.perform(post("/api/v1/orders/" + code + "/" + action).with(staff()));
    }

    private long countOrders() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM customer_order WHERE customer_id = ?", Long.class, customerId);
        return n == null ? 0 : n;
    }

    private boolean stockReleased(String code) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT stock_released FROM customer_order WHERE order_code = ?", Boolean.class, code));
    }

    private static String code(ResultActions result) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(), "$.data.orderCode");
    }

    private static LocalDate tomorrow() {
        return LocalDate.now(DeliverySlot.SHOP_ZONE).plusDays(1);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
