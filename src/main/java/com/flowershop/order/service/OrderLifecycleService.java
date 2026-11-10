package com.flowershop.order.service;

import com.flowershop.common.error.BusinessException;
import com.flowershop.order.client.InventoryClient;
import com.flowershop.order.client.PaymentClient;
import com.flowershop.order.config.OrderProperties;
import com.flowershop.order.domain.CancelledBy;
import com.flowershop.order.domain.CustomerOrder;
import com.flowershop.order.domain.DepositOutcome;
import com.flowershop.order.domain.OrderStatus;
import com.flowershop.order.dto.OrderResponse;
import com.flowershop.order.error.OrderErrorCode;
import com.flowershop.order.repository.CustomerOrderRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Đổi trạng thái đơn sau khi đặt. Các quy tắc giữ cho đơn, kho và tiền luôn khớp nhau:
 * <ul>
 *   <li><b>Xác nhận</b>: gọi inventory confirm TRƯỚC, thành công mới ghi CONFIRMED. Ngược lại (ghi trước, confirm lỗi)
 *       thì phiếu giữ hàng hết hạn trong khi đơn đã xác nhận: bán thứ không còn giữ.</li>
 *   <li><b>Hủy</b>: ghi CANCELLED TRƯỚC, rồi mới nhả hàng và quyết toán tiền cọc với payment-service.
 *       Service nào lỗi thì job gọi lại tới khi xong (cả hai idempotent).</li>
 *   <li><b>Hết hạn cọc</b>: hỏi payment-service TRƯỚC (nó là trọng tài về tiền): tiền vừa tới thì đơn tiếp tục,
 *       không thì mới hủy.</li>
 * </ul>
 */
@Slf4j
@Service
public class OrderLifecycleService {

    static final String EXPIRED_REASON = "Quá hạn xác nhận, hệ thống tự hủy";
    static final String PAYMENT_EXPIRED_REASON = "Quá hạn đặt cọc, hệ thống tự hủy";

    private final CustomerOrderRepository orders;
    private final HistoryRecorder history;
    private final InventoryClient inventory;
    private final PaymentClient payments;
    private final OrderProperties props;
    private final Clock clock;
    private final TransactionTemplate tx;

    public OrderLifecycleService(CustomerOrderRepository orders, HistoryRecorder history, InventoryClient inventory,
                                 PaymentClient payments, OrderProperties props, Clock clock,
                                 PlatformTransactionManager txManager) {
        this.orders = orders;
        this.history = history;
        this.inventory = inventory;
        this.payments = payments;
        this.props = props;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
    }

    /**
     * payment-service báo đã nhận tiền. Idempotent (outbox bên kia có thể gửi lại).
     * Đơn đã hủy thì ném CANCELLED_BEFORE_PAYMENT: payment-service ghi nhận khoản này phải hoàn.
     */
    public OrderResponse paymentReceived(String orderCode, BigDecimal amount, Instant paidAt) {
        return tx.execute(s -> {
            CustomerOrder order = lockOrThrow(orderCode);
            if (order.markPaid(amount, paidAt)) {
                history.record(order, OrderStatus.AWAITING_PAYMENT, OrderStatus.PENDING, "Đã nhận " + amount.toPlainString());
                log.info("Order={} paid {} -> PENDING", orderCode, amount);
            }
            return OrderMapper.toResponse(order);
        });
    }

    public OrderResponse confirm(String orderCode) {
        CustomerOrder current = orders.findByOrderCode(orderCode)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.ORDER_NOT_FOUND));
        if (current.getStatus() == OrderStatus.AWAITING_PAYMENT) {
            throw new BusinessException(OrderErrorCode.AWAITING_PAYMENT);
        }
        if (current.getStatus() != OrderStatus.PENDING) {
            throw new BusinessException(OrderErrorCode.INVALID_TRANSITION);
        }
        try {
            inventory.confirm(orderCode);
        } catch (BusinessException e) {
            if (e.getErrorCode() == OrderErrorCode.HOLD_EXPIRED) {
                cancelInDb(orderCode, null, "Phiếu giữ hàng đã hết hạn trước khi xác nhận", CancelledBy.SYSTEM);
                afterCancel(orderCode);
            }
            throw e;
        }
        return tx.execute(s -> {
            // Đọc lại có khóa: trong lúc gọi inventory, đơn có thể đã bị hủy (khi đó confirm() ném INVALID_TRANSITION)
            CustomerOrder order = lockOrThrow(orderCode);
            order.confirm(clock.instant());
            history.record(order, OrderStatus.PENDING, OrderStatus.CONFIRMED, null);
            log.info("Confirmed order={}", orderCode);
            return OrderMapper.toResponse(order);
        });
    }

    /**
     * CONFIRMED → PREPARING → DELIVERING → DELIVERED. {@code expectedFrom}: nhân viên bấm hai lần
     * không làm đơn nhảy hai bước.
     */
    public OrderResponse advance(String orderCode, OrderStatus expectedFrom) {
        return tx.execute(s -> {
            CustomerOrder order = lockOrThrow(orderCode);
            if (order.getStatus() != expectedFrom) {
                throw new BusinessException(OrderErrorCode.INVALID_TRANSITION);
            }
            OrderStatus from = order.advance(clock.instant());
            history.record(order, from, order.getStatus(), null);
            log.info("Order={} {} -> {}", orderCode, from, order.getStatus());
            return OrderMapper.toResponse(order);
        });
    }

    /**
     * @param customerId khách tự hủy: chỉ hủy được đơn của mình, đã cọc thì MẤT CỌC. null = nhân viên hủy: hoàn cọc.
     */
    public OrderResponse cancel(String orderCode, Long customerId, String reason) {
        cancelInDb(orderCode, customerId, reason, customerId != null ? CancelledBy.CUSTOMER : CancelledBy.SHOP);
        afterCancel(orderCode);
        return OrderMapper.toResponse(orders.findByOrderCode(orderCode).orElseThrow());
    }

    /** Job: đơn chờ cọc quá hạn. @return số đơn đã hủy */
    public int expireAwaitingPayment(Instant now) {
        List<String> codes = orders.findAwaitingPaymentPastDeadline(now, PageRequest.of(0, props.jobs().batchSize()));
        int cancelled = 0;
        for (String code : codes) {
            try {
                PaymentClient.CancelResult result = payments.cancel(code, PaymentClient.CancelReason.EXPIRED, false);
                if (result.paid()) {
                    // Tiền tới đúng lúc hết hạn: payment-service đã giữ tiền -> đơn tiếp tục như bình thường
                    paymentReceived(code, result.paidAmount(), result.paidAt());
                    continue;
                }
                boolean done = Boolean.TRUE.equals(tx.execute(s -> {
                    CustomerOrder order = lockOrThrow(code);
                    if (order.getStatus() != OrderStatus.AWAITING_PAYMENT) {
                        return false;
                    }
                    OrderStatus from = order.cancel(PAYMENT_EXPIRED_REASON, CancelledBy.SYSTEM, now);
                    order.settlePayment(DepositOutcome.NONE);   // payment-service đã hủy khoản này ở trên
                    history.record(order, from, OrderStatus.CANCELLED, PAYMENT_EXPIRED_REASON);
                    return true;
                }));
                if (done) {
                    releaseStock(code);
                    cancelled++;
                }
            } catch (RuntimeException e) {
                log.warn("Expire awaiting-payment order={} failed, will retry: {}", code, e.getMessage());
            }
        }
        if (cancelled > 0) {
            log.info("Cancelled {} orders past deposit deadline", cancelled);
        }
        return cancelled;
    }

    /** Job: đã cọc nhưng shop không xác nhận kịp (tính từ lúc nhận tiền). Lỗi phía shop: hoàn cọc. */
    public int expireOverduePending(Instant now) {
        List<String> codes = tx.execute(s -> orders
                .findOverduePendingForUpdate(now.minus(props.rules().pendingTtl()), props.jobs().batchSize())
                .stream()
                .map(order -> {
                    OrderStatus from = order.cancel(EXPIRED_REASON, CancelledBy.SYSTEM, now);
                    history.record(order, from, OrderStatus.CANCELLED, EXPIRED_REASON);
                    return order.getOrderCode();
                })
                .toList());
        codes.forEach(this::afterCancel);
        if (!codes.isEmpty()) {
            log.info("Expired {} pending orders", codes.size());
        }
        return codes.size();
    }

    /** Job: đơn đã hủy mà lần nhả hàng / quyết toán cọc trước bị lỗi. */
    public void retryAfterCancel() {
        PageRequest batch = PageRequest.of(0, props.jobs().batchSize());
        orders.findUnreleasedOrderCodes(batch).forEach(this::releaseStock);
        orders.findUnsettledPaymentOrderCodes(batch).forEach(this::settlePayment);
    }

    private void cancelInDb(String orderCode, Long customerId, String reason, CancelledBy by) {
        tx.executeWithoutResult(s -> {
            CustomerOrder order = lockOrThrow(orderCode);
            if (customerId != null && !customerId.equals(order.getCustomerId())) {
                throw new BusinessException(OrderErrorCode.ORDER_NOT_FOUND);   // không lộ đơn của người khác
            }
            String why = reason == null || reason.isBlank() ? null : reason.strip();
            OrderStatus from = order.cancel(why, by, clock.instant());
            history.record(order, from, OrderStatus.CANCELLED, why);
            log.info("Cancelled order={} from={} by={}", orderCode, from, by);
        });
    }

    private void afterCancel(String orderCode) {
        releaseStock(orderCode);
        settlePayment(orderCode);
    }

    /** Nhả hàng rồi đánh dấu. Lỗi thì để nguyên stock_released = false cho job lần sau. */
    void releaseStock(String orderCode) {
        try {
            inventory.release(orderCode);
            tx.executeWithoutResult(s -> orders.markStockReleased(orderCode));
        } catch (RuntimeException e) {
            log.warn("Release stock for order={} failed, will retry: {}", orderCode, e.getMessage());
        }
    }

    /**
     * Báo payment-service đơn đã hủy, nhận lại kết luận về tiền cọc (mất / hoàn). Lỗi thì để
     * payment_settled = false cho job lần sau.
     */
    void settlePayment(String orderCode) {
        try {
            CustomerOrder order = orders.findByOrderCode(orderCode).orElseThrow();
            if (order.isPaymentSettled()) {
                return;
            }
            PaymentClient.CancelReason reason = order.getCancelledBy() == CancelledBy.CUSTOMER
                    ? PaymentClient.CancelReason.CUSTOMER_CANCELLED
                    : PaymentClient.CancelReason.SHOP_CANCELLED;
            PaymentClient.CancelResult result = payments.cancel(orderCode, reason, order.hasPaid());
            DepositOutcome outcome = switch (result.status()) {
                case "FORFEITED" -> DepositOutcome.FORFEITED;
                case "CANCELLED" -> DepositOutcome.NONE;
                default -> DepositOutcome.REFUND_PENDING;   // REFUND_PENDING, LATE_PAID: shop phải chuyển trả
            };
            tx.executeWithoutResult(s -> lockOrThrow(orderCode).settlePayment(outcome));
            log.info("Order={} payment settled: {}", orderCode, outcome);
        } catch (RuntimeException e) {
            log.warn("Settle payment for order={} failed, will retry: {}", orderCode, e.getMessage());
        }
    }

    private CustomerOrder lockOrThrow(String orderCode) {
        return orders.findByOrderCodeForUpdate(orderCode)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.ORDER_NOT_FOUND));
    }
}
