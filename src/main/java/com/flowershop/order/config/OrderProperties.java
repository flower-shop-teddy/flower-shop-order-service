package com.flowershop.order.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;
import java.time.Duration;

/** Cấu hình order.* trong application.yml. Sai cấu hình thì service không khởi động (fail fast). */
@Validated
@ConfigurationProperties(prefix = "order")
public record OrderProperties(
        @Valid @NotNull Rules rules,
        @Valid @NotNull Jobs jobs,
        @Valid @NotNull ServiceClient serviceClient,
        @Valid @NotNull Endpoint identity,
        @Valid @NotNull Endpoint catalog,
        @Valid @NotNull Endpoint customer,
        @Valid @NotNull Endpoint inventory,
        @Valid @NotNull Endpoint payment,
        @Valid @NotNull Shop shop
) {
    /** Thông tin cửa hàng hiện cho khách (vd số gọi khi muốn đổi đơn thay vì hủy mất cọc). */
    public record Shop(@NotBlank String supportPhone) {
    }

    /**
     * @param depositPercent % tổng đơn khách cọc trước (làm tròn lên nghìn đồng)
     * @param paymentTtl     khách phải chuyển cọc trong thời gian này, quá thì đơn tự hủy
     * @param pendingTtl     đã cọc rồi, shop phải xác nhận trong thời gian này (tính từ lúc nhận tiền), quá thì tự hủy
     * @param holdBuffer     inventory giữ hàng = paymentTtl + pendingTtl + holdBuffer: đơn luôn hủy trước, phiếu giữ hết hạn sau
     * @param minLeadTime    đặt trước tối thiểu bao lâu so với đầu khung giờ giao (thời gian cắm hoa + đi đường)
     * @param maxAdvanceDays đặt trước tối đa bao nhiêu ngày (hoa tươi, kho chỉ có hàng vài ngày tới)
     */
    public record Rules(
            @Min(1) @Max(100) int depositPercent,
            @NotNull Duration paymentTtl,
            @NotNull Duration pendingTtl,
            @NotNull Duration holdBuffer,
            @NotNull Duration minLeadTime,
            @Min(1) @Max(30) int maxAdvanceDays,
            @NotNull @PositiveOrZero BigDecimal shippingFee,
            @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency
    ) {
    }

    public record Jobs(boolean enabled, @Min(1) @Max(1000) int batchSize) {
    }

    /** Tài khoản của order-service ở identity (client_credentials). Secret lấy từ biến môi trường. */
    public record ServiceClient(@NotBlank String clientId, @NotBlank String secret) {
        @Override
        public String toString() {
            return "ServiceClient[clientId=" + clientId + "]";
        }
    }

    public record Endpoint(@NotBlank String baseUrl, @NotNull Duration connectTimeout, @NotNull Duration readTimeout) {
    }
}
