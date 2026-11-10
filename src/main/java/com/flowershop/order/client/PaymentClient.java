package com.flowershop.order.client;

import com.flowershop.common.api.ApiResponse;
import com.flowershop.common.client.Idempotent;
import com.flowershop.common.client.RemoteServiceException;
import com.flowershop.common.client.ServiceClientFactory;
import com.flowershop.common.client.ServiceTokenClient;
import com.flowershop.common.error.BusinessException;
import com.flowershop.order.config.AppConfig;
import com.flowershop.order.config.OrderProperties;
import com.flowershop.order.domain.PaymentOption;
import com.flowershop.order.error.OrderErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.PostExchange;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Tạo / hủy khoản thanh toán bên payment-service (API /internal, service token payment:create, payment:cancel).
 * Cả hai idempotent theo orderCode: được thử lại, và bù trừ được khi không rõ kết quả.
 */
@Slf4j
@Component
public class PaymentClient {

    /** Kết quả hủy: payment-service là trọng tài, trả trạng thái THỰC TẾ của khoản tiền. */
    public record CancelResult(String status, BigDecimal paidAmount, Instant paidAt) {
        public boolean paid() {
            return "PAID".equals(status);
        }
    }

    public enum CancelReason { EXPIRED, CUSTOMER_CANCELLED, SHOP_CANCELLED }

    record CreateBody(String orderCode, Long customerId, String purpose, BigDecimal amount, String currency,
                      Instant expiresAt) {
    }

    record CancelBody(CancelReason reason, boolean orderKnewPaid) {
    }

    record Payment(String paymentCode, String status, BigDecimal paidAmount, Instant paidAt) {
    }

    interface PaymentApi {
        @Idempotent
        @PostExchange("/internal/v1/payments")
        ApiResponse<Payment> create(@RequestBody CreateBody body);

        @Idempotent
        @PostExchange("/internal/v1/payments/{orderCode}/cancel")
        ApiResponse<Payment> cancel(@PathVariable String orderCode, @RequestBody CancelBody body);
    }

    private final PaymentApi api;

    public PaymentClient(ServiceClientFactory clients, OrderProperties props, ServiceTokenClient serviceToken) {
        this.api = clients.create(PaymentApi.class, AppConfig.endpoint("payment-service", props.payment()), serviceToken);
    }

    public void create(String orderCode, Long customerId, PaymentOption option, BigDecimal amount, String currency,
                       Instant expiresAt) {
        try {
            api.create(new CreateBody(orderCode, customerId, option.name(), amount, currency, expiresAt));
        } catch (RemoteServiceException e) {
            log.error("payment create failed for order={}: {}", orderCode, e.getMessage(), e);
            throw new BusinessException(OrderErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    /** Không có khoản thanh toán (tạo chưa thành công) thì coi như đã hủy. */
    public CancelResult cancel(String orderCode, CancelReason reason, boolean orderKnewPaid) {
        try {
            Payment p = api.cancel(orderCode, new CancelBody(reason, orderKnewPaid)).data();
            return new CancelResult(p.status(), p.paidAmount(), p.paidAt());
        } catch (RemoteServiceException e) {
            if (e.hasCode("PAY-404-001")) {
                return new CancelResult("CANCELLED", null, null);
            }
            log.error("payment cancel failed for order={}: {}", orderCode, e.getMessage(), e);
            throw new BusinessException(OrderErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }
}
