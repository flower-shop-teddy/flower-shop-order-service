package com.flowershop.order.dto;

import java.math.BigDecimal;

/** Luật đặt đơn web cần hiện cho khách. Lấy từ cấu hình server: đổi cấu hình là web đổi theo, không sửa frontend. */
public record OrderPolicyResponse(int depositPercent, long paymentTtlMinutes, BigDecimal shippingFee, String currency,
                                  String supportPhone) {
}
