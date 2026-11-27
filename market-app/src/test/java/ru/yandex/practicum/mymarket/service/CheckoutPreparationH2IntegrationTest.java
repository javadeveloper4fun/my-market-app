package ru.yandex.practicum.mymarket.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Mono;
import ru.yandex.practicum.mymarket.model.CheckoutAttempt;
import ru.yandex.practicum.mymarket.model.OrderItem;
import ru.yandex.practicum.mymarket.repository.CheckoutAttemptRepository;
import ru.yandex.practicum.mymarket.repository.OrderItemRepository;
import ru.yandex.practicum.mymarket.repository.OrderRepository;
import ru.yandex.practicum.mymarket.support.DatabaseResetTest;

@SpringBootTest
@ActiveProfiles("test")
class CheckoutPreparationH2IntegrationTest extends DatabaseResetTest {

    private static final Long USER_ID = 1L;

    @Autowired
    private CheckoutPreparationService checkoutPreparationService;

    @Autowired
    private CheckoutAttemptRepository checkoutAttemptRepository;

    @Autowired
    private OrderRepository orderRepository;

    @MockitoBean
    private OrderItemRepository orderItemRepository;

    @BeforeEach
    void seedUser() {
        databaseClient
                .sql("MERGE INTO users (id, username, password_hash, enabled, created_at) "
                        + "KEY(id) VALUES (1, 'test', '{noop}p', true, CURRENT_TIMESTAMP)")
                .then()
                .block();
    }

    @Test
    void preparationRollsBackWhenOrderItemSaveFails() {
        when(orderItemRepository.save(any(OrderItem.class))).thenReturn(Mono.error(new RuntimeException("boom")));

        PreparedOrder prepared =
                PreparedOrder.of(List.of(new OrderItem(null, 1L, "Куртка", new BigDecimal("1000"), 1)));
        CheckoutAttempt attempt = new CheckoutAttempt("attempt-rollback", USER_ID);
        attempt.setPaymentAmount(1000L);

        assertThatThrownBy(() -> checkoutPreparationService
                        .prepare(attempt, prepared, USER_ID)
                        .block())
                .isInstanceOf(RuntimeException.class)
                .hasMessage("boom");

        assertThat(checkoutAttemptRepository.count().block()).isZero();
        assertThat(orderRepository.count().block()).isZero();
    }
}
