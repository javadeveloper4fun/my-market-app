package ru.yandex.practicum.mymarket.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import ru.yandex.practicum.mymarket.model.CheckoutAttempt;
import ru.yandex.practicum.mymarket.model.Order;
import ru.yandex.practicum.mymarket.payments.AttemptConflictException;
import ru.yandex.practicum.mymarket.repository.CheckoutAttemptRepository;
import ru.yandex.practicum.mymarket.repository.OrderRepository;
import ru.yandex.practicum.mymarket.support.DatabaseResetTest;

@SpringBootTest
@ActiveProfiles("test")
class CheckoutFinalizationServiceIntegrationTest extends DatabaseResetTest {

    private static final Long USER_ID = 1L;

    @Autowired
    private CheckoutFinalizationService checkoutFinalizationService;

    @Autowired
    private CheckoutAttemptRepository checkoutAttemptRepository;

    @Autowired
    private OrderRepository orderRepository;

    @BeforeEach
    void seedUser() {
        databaseClient
                .sql("MERGE INTO users (id, username, password_hash, enabled, created_at) "
                        + "KEY(id) VALUES (1, 'test', '{noop}p', true, CURRENT_TIMESTAMP)")
                .then()
                .block();
    }

    @Test
    void paidOrderIsNotConvertedToRefusal() {
        Order order = new Order(USER_ID, Order.Status.PAID.name(), "attempt-paid");
        order = orderRepository.save(order).block();
        Long orderId = order.getId();

        CheckoutAttempt attempt = new CheckoutAttempt("attempt-paid", USER_ID);
        attempt.setOrderId(orderId);
        attempt.setStatus(CheckoutAttempt.Status.PAID.name());
        attempt.setPaymentAmount(2000L);
        attempt = checkoutAttemptRepository.save(attempt).block();
        Long attemptId = attempt.getId();

        assertThatThrownBy(() -> checkoutFinalizationService
                        .finishFailure(
                                orderId,
                                attemptId,
                                USER_ID,
                                Order.Status.INSUFFICIENT_FUNDS,
                                CheckoutAttempt.Status.INSUFFICIENT_FUNDS)
                        .block())
                .isInstanceOf(AttemptConflictException.class);

        // Попытка осталась PAID, заказ остался PAID — нет противоречия.
        CheckoutAttempt freshAttempt =
                checkoutAttemptRepository.findById(attemptId).block();
        assertThat(freshAttempt).isNotNull();
        assertThat(freshAttempt.getStatus()).isEqualTo(CheckoutAttempt.Status.PAID.name());
        Order freshOrder = orderRepository.findById(orderId).block();
        assertThat(freshOrder).isNotNull();
        assertThat(freshOrder.getStatus()).isEqualTo(Order.Status.PAID.name());
    }

    @Test
    void timeoutOrderConvertedToInsufficientFunds() {
        Order order = new Order(USER_ID, Order.Status.PAYMENT_TIMEOUT.name(), "attempt-timeout");
        order = orderRepository.save(order).block();
        Long orderId = order.getId();

        CheckoutAttempt attempt = new CheckoutAttempt("attempt-timeout", USER_ID);
        attempt.setOrderId(orderId);
        attempt.setStatus(CheckoutAttempt.Status.PAYMENT_TIMEOUT.name());
        attempt.setPaymentAmount(2000L);
        attempt = checkoutAttemptRepository.save(attempt).block();
        Long attemptId = attempt.getId();

        checkoutFinalizationService
                .finishFailure(
                        orderId,
                        attemptId,
                        USER_ID,
                        Order.Status.INSUFFICIENT_FUNDS,
                        CheckoutAttempt.Status.INSUFFICIENT_FUNDS)
                .block();

        CheckoutAttempt freshAttempt =
                checkoutAttemptRepository.findById(attemptId).block();
        assertThat(freshAttempt).isNotNull();
        assertThat(freshAttempt.getStatus()).isEqualTo(CheckoutAttempt.Status.INSUFFICIENT_FUNDS.name());
        Order freshOrder = orderRepository.findById(orderId).block();
        assertThat(freshOrder).isNotNull();
        assertThat(freshOrder.getStatus()).isEqualTo(Order.Status.INSUFFICIENT_FUNDS.name());
    }

    @Test
    void timeoutOrderConvertedToInvalidPaymentRequest() {
        Order order = new Order(USER_ID, Order.Status.PAYMENT_TIMEOUT.name(), "attempt-invalid");
        order = orderRepository.save(order).block();
        Long orderId = order.getId();

        CheckoutAttempt attempt = new CheckoutAttempt("attempt-invalid", USER_ID);
        attempt.setOrderId(orderId);
        attempt.setStatus(CheckoutAttempt.Status.PAYMENT_TIMEOUT.name());
        attempt.setPaymentAmount(2000L);
        attempt = checkoutAttemptRepository.save(attempt).block();
        Long attemptId = attempt.getId();

        checkoutFinalizationService
                .finishFailure(
                        orderId,
                        attemptId,
                        USER_ID,
                        Order.Status.INVALID_PAYMENT_REQUEST,
                        CheckoutAttempt.Status.INVALID_PAYMENT_REQUEST)
                .block();

        CheckoutAttempt freshAttempt =
                checkoutAttemptRepository.findById(attemptId).block();
        assertThat(freshAttempt).isNotNull();
        assertThat(freshAttempt.getStatus()).isEqualTo(CheckoutAttempt.Status.INVALID_PAYMENT_REQUEST.name());
        Order freshOrder = orderRepository.findById(orderId).block();
        assertThat(freshOrder).isNotNull();
        assertThat(freshOrder.getStatus()).isEqualTo(Order.Status.INVALID_PAYMENT_REQUEST.name());
    }
}
