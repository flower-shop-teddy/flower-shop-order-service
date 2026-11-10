package com.flowershop.order.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Khách trả trước bao nhiêu. COD: đơn cũ, trước khi có đặt cọc. */
public enum PaymentOption {
    COD, DEPOSIT, FULL;

    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);

    /**
     * Số tiền phải chuyển trước, luôn là SỐ NGUYÊN đồng (VietQR / chuyển khoản không có phần lẻ; tổng đơn tính từ giá
     * NUMERIC(19,4) nên có dạng 730000.0000). DEPOSIT: {@code percent}% tổng đơn, LÀM TRÒN LÊN nghìn đồng (dễ chuyển
     * khoản), không vượt quá tổng đơn. FULL: toàn bộ.
     */
    public BigDecimal amountDueNow(BigDecimal total, int percent) {
        return switch (this) {
            case COD -> BigDecimal.ZERO;
            case FULL -> total.setScale(0, RoundingMode.CEILING);
            case DEPOSIT -> total.multiply(BigDecimal.valueOf(percent))
                    .divide(BigDecimal.valueOf(100).multiply(THOUSAND), 0, RoundingMode.CEILING)
                    .multiply(THOUSAND)
                    .min(total);
        };
    }
}
