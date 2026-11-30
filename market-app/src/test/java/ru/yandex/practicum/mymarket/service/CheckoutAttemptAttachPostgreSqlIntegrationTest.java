package ru.yandex.practicum.mymarket.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockUser;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.reactive.server.WebTestClient;
import ru.yandex.practicum.mymarket.PostgreSqlTestContainerConfiguration;
import ru.yandex.practicum.mymarket.model.CheckoutAttempt;
import ru.yandex.practicum.mymarket.model.Item;
import ru.yandex.practicum.mymarket.model.Order;
import ru.yandex.practicum.mymarket.model.OrderItem;
import ru.yandex.practicum.mymarket.model.User;
import ru.yandex.practicum.mymarket.repository.CheckoutAttemptRepository;
import ru.yandex.practicum.mymarket.repository.ItemRepository;
import ru.yandex.practicum.mymarket.repository.OrderItemRepository;
import ru.yandex.practicum.mymarket.repository.OrderRepository;
import ru.yandex.practicum.mymarket.repository.UserRepository;
import ru.yandex.practicum.mymarket.support.DatabaseResetTest;
import ru.yandex.practicum.mymarket.support.StubPaymentsConfiguration;

/**
 * Проверка привязки существующего заказа к попытке без {@code orderId} на PostgreSQL.
 *
 * <p>Вызов {@code checkout(attemptId)} идёт через прокси и проверяет, что
 * {@code attachOrder()} открывает write-транзакцию, а не наследует read-only
 * транзакцию класса подготовки.
 */
@SpringBootTest
@AutoConfigureWebTestClient
@ActiveProfiles("testcontainers")
@Import({StubPaymentsConfiguration.class, PostgreSqlTestContainerConfiguration.class})
class CheckoutAttemptAttachPostgreSqlIntegrationTest extends DatabaseResetTest {

    private static final String ATTEMPT_ID = "attempt-attach";
    private static final long INITIAL_BALANCE = 1_000_000L;
    private static final long PRICE = 4_500L;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private ItemRepository itemRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderItemRepository orderItemRepository;

    @Autowired
    private CheckoutAttemptRepository checkoutAttemptRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private StubPaymentsConfiguration.StubPaymentsGateway payments;

    private WebTestClient client;
    private User user;
    private Order order;

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToApplicationContext(context)
                .apply(springSecurity())
                .configureClient()
                .build();
        payments.setBalance(INITIAL_BALANCE);
        payments.setUnavailable(false);

        databaseClient
                .sql("INSERT INTO users (username, password_hash, enabled, created_at) "
                        + "VALUES ('user1','{noop}password',true,CURRENT_TIMESTAMP)")
                .then()
                .block();
        user = userRepository.findByUsername("user1").block();
        Item item = itemRepository
                .save(new Item("Куртка", "Тёплая", "images/jacket.jpg", BigDecimal.valueOf(PRICE)))
                .block();
        order = orderRepository
                .save(new Order(user.getId(), Order.Status.AWAITING_PAYMENT.name(), ATTEMPT_ID))
                .block();
        orderItemRepository
                .save(new OrderItem(order.getId(), item.getId(), "Куртка", BigDecimal.valueOf(PRICE), 1))
                .block();
        CheckoutAttempt attempt = new CheckoutAttempt(ATTEMPT_ID, user.getId());
        attempt.setPaymentAmount(PRICE);
        checkoutAttemptRepository.save(attempt).block();
    }

    @Override
    protected List<String> resetStatements() {
        return postgreSqlResetStatements();
    }

    @Test
    void attachesExistingOrderToAttemptWithoutOrderId() {
        authed().post()
                .uri("/buy?attemptId=" + ATTEMPT_ID)
                .exchange()
                .expectStatus()
                .is3xxRedirection()
                .expectHeader()
                .value(
                        "Location",
                        location -> assertThat(location).isEqualTo("/orders/" + order.getId() + "?newOrder=true"));

        CheckoutAttempt attached =
                checkoutAttemptRepository.findByAttemptId(ATTEMPT_ID).block();
        assertThat(attached).isNotNull();
        assertThat(attached.getOrderId()).isEqualTo(order.getId());
        assertThat(attached.getStatus()).isEqualTo(CheckoutAttempt.Status.PAID.name());
        assertThat(attached.getActiveUserId()).isNull();
        assertThat(orderRepository.findById(order.getId()).block().getStatus()).isEqualTo(Order.Status.PAID.name());
        assertThat(payments.getBalance(user.getId()).block()).isEqualTo(INITIAL_BALANCE - PRICE);
    }

    private WebTestClient authed() {
        return client.mutateWith(mockUser("user1").roles("USER")).mutateWith(csrf());
    }
}
