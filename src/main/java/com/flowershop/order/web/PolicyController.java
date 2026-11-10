package com.flowershop.order.web;

import com.flowershop.common.api.ApiResponse;
import com.flowershop.order.config.OrderProperties;
import com.flowershop.order.dto.OrderPolicyResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class PolicyController {

    private final OrderProperties props;

    /** Public: % cọc, hạn chuyển cọc, phí giao, số gọi cửa hàng. */
    @GetMapping("/api/v1/orders/policy")
    public ApiResponse<OrderPolicyResponse> policy() {
        OrderProperties.Rules r = props.rules();
        return ApiResponse.success(new OrderPolicyResponse(r.depositPercent(), r.paymentTtl().toMinutes(),
                r.shippingFee(), r.currency(), props.shop().supportPhone()));
    }
}
