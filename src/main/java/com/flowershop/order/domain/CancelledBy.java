package com.flowershop.order.domain;

/** Ai hủy đơn: quyết định tiền cọc (khách hủy thì mất cọc, shop / hệ thống hủy thì hoàn). */
public enum CancelledBy {
    CUSTOMER, SHOP, SYSTEM
}
