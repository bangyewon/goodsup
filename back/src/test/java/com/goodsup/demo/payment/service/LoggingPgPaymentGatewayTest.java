package com.goodsup.demo.payment.service;

import com.goodsup.demo.payment.domain.enums.PaymentMethod;
import com.goodsup.demo.payment.dto.request.PgChargeRequest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoggingPgPaymentGatewayTest {

    private final LoggingPgPaymentGateway gateway = new LoggingPgPaymentGateway();

    @Test
    void 같은_키_같은_요청이면_첫_승인을_재생한다() {
        PgChargeRequest request = new PgChargeRequest(1L, 1000, PaymentMethod.CARD, "order-1");

        String first = gateway.charge(request).pgTransactionId();
        String second = gateway.charge(request).pgTransactionId();

        assertThat(second).isEqualTo(first);
    }

    @Test
    void 다른_키면_새로_승인한다() {
        String first = gateway.charge(new PgChargeRequest(1L, 1000, PaymentMethod.CARD, "order-1")).pgTransactionId();
        String second = gateway.charge(new PgChargeRequest(2L, 1000, PaymentMethod.CARD, "order-2")).pgTransactionId();

        assertThat(second).isNotEqualTo(first);
    }

    @Test
    void 같은_키에_금액이_다르면_예외로_거절한다() {
        gateway.charge(new PgChargeRequest(1L, 1000, PaymentMethod.CARD, "order-1"));

        assertThatThrownBy(() -> gateway.charge(new PgChargeRequest(1L, 2000, PaymentMethod.CARD, "order-1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("order-1");
    }
}
