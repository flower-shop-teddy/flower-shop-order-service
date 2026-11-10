package com.flowershop.order.web;

import com.flowershop.common.api.ApiResponse;
import com.flowershop.order.dto.OrderResponse;
import com.flowershop.order.dto.PaymentReceivedRequest;
import com.flowershop.order.service.OrderLifecycleService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Chỉ payment-service gọi (service token, quyền order:payment-callback). */
@RestController
@RequestMapping("/internal/v1/orders")
@RequiredArgsConstructor
public class InternalOrderController {

    private final OrderLifecycleService lifecycle;

    /** Idempotent. Đơn đã hủy: ORD-409-006 (payment-service ghi nhận khoản này phải hoàn). */
    @PostMapping("/{orderCode}/payment-received")
    @PreAuthorize("hasAuthority('order:payment-callback')")
    public ApiResponse<OrderResponse> paymentReceived(@PathVariable String orderCode,
                                                      @Valid @RequestBody PaymentReceivedRequest req) {
        return ApiResponse.success(lifecycle.paymentReceived(orderCode, req.amount(), req.paidAt()));
    }
}
