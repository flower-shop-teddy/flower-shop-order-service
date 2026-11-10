-- Đặt cọc / thanh toán trước bằng QR. Tiền thật do payment-service quản lý; đơn chỉ giữ bản tóm tắt.
--
-- Đơn cũ (đặt trước khi có tính năng này) là COD: không cần cọc, không có gì để quyết toán.

ALTER TABLE customer_order DROP CONSTRAINT ck_customer_order_status;
ALTER TABLE customer_order ADD CONSTRAINT ck_customer_order_status CHECK (status IN
    ('AWAITING_PAYMENT', 'PENDING', 'CONFIRMED', 'PREPARING', 'DELIVERING', 'DELIVERED', 'CANCELLED'));

ALTER TABLE customer_order
    ADD COLUMN payment_option   VARCHAR(10)    NOT NULL DEFAULT 'COD',
    ADD COLUMN amount_due_now   NUMERIC(19, 4) NOT NULL DEFAULT 0,   -- tiền cọc (hoặc toàn bộ) khách phải chuyển trước
    ADD COLUMN payment_deadline TIMESTAMPTZ,                         -- hạn chuyển, quá hạn đơn tự hủy
    ADD COLUMN paid_amount      NUMERIC(19, 4),
    ADD COLUMN paid_at          TIMESTAMPTZ,
    ADD COLUMN deposit_outcome  VARCHAR(20),                         -- khi hủy: mất cọc hay được hoàn
    ADD COLUMN cancelled_by     VARCHAR(10),                         -- CUSTOMER: mất cọc; SHOP / SYSTEM: hoàn cọc
    -- Đơn đã hủy nhưng CHƯA báo được payment-service (payment lỗi lúc hủy): job gọi lại tới khi xong
    ADD COLUMN payment_settled  BOOLEAN        NOT NULL DEFAULT TRUE;

ALTER TABLE customer_order ADD CONSTRAINT ck_customer_order_payment_option
    CHECK (payment_option IN ('COD', 'DEPOSIT', 'FULL'));
ALTER TABLE customer_order ADD CONSTRAINT ck_customer_order_due
    CHECK (amount_due_now >= 0 AND amount_due_now <= total);
ALTER TABLE customer_order ADD CONSTRAINT ck_customer_order_deposit_outcome
    CHECK (deposit_outcome IS NULL OR deposit_outcome IN ('NONE', 'FORFEITED', 'REFUND_PENDING'));
-- Đơn chờ cọc phải có hạn; đã nhận tiền thì phải biết bao nhiêu, lúc nào
ALTER TABLE customer_order ADD CONSTRAINT ck_customer_order_awaiting
    CHECK (status <> 'AWAITING_PAYMENT' OR payment_deadline IS NOT NULL);
ALTER TABLE customer_order ADD CONSTRAINT ck_customer_order_cancelled_by
    CHECK (cancelled_by IS NULL OR cancelled_by IN ('CUSTOMER', 'SHOP', 'SYSTEM'));
ALTER TABLE customer_order ADD CONSTRAINT ck_customer_order_paid
    CHECK ((paid_at IS NULL) = (paid_amount IS NULL));

CREATE INDEX idx_customer_order_awaiting ON customer_order (payment_deadline) WHERE status = 'AWAITING_PAYMENT';
CREATE INDEX idx_customer_order_unsettled ON customer_order (cancelled_at)
    WHERE status = 'CANCELLED' AND payment_settled = FALSE;
