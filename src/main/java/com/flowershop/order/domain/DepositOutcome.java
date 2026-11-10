package com.flowershop.order.domain;

/** Khi đơn hủy: chuyện gì xảy ra với tiền khách đã chuyển trước. */
public enum DepositOutcome {
    /** Chưa chuyển tiền: không có gì */
    NONE,
    /** Khách tự hủy sau khi cọc: shop giữ cọc */
    FORFEITED,
    /** Shop hủy (hoặc tiền tới muộn): shop phải chuyển trả */
    REFUND_PENDING
}
