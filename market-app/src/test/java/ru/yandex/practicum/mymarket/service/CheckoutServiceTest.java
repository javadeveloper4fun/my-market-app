package ru.yandex.practicum.mymarket.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;
import ru.yandex.practicum.mymarket.model.CheckoutAttempt;
import ru.yandex.practicum.mymarket.model.Order;
import ru.yandex.practicum.mymarket.model.OrderItem;
import ru.yandex.practicum.mymarket.model.User;
import ru.yandex.practicum.mymarket.payments.CheckoutRestartException;
import ru.yandex.practicum.mymarket.payments.InsufficientFundsException;
import ru.yandex.practicum.mymarket.payments.InvalidPaymentRequestException;
import ru.yandex.practicum.mymarket.payments.PaymentResult;
import ru.yandex.practicum.mymarket.payments.PaymentsGateway;
import ru.yandex.practicum.mymarket.payments.PaymentsUnavailableException;
import ru.yandex.practicum.mymarket.repository.CheckoutAttemptRepository;
import ru.yandex.practicum.mymarket.security.CurrentUserProvider;
import ru.yandex.practicum.mymarket.service.CheckoutPreparationService.CheckoutPreparation;

@ExtendWith(MockitoExtension.class)
class CheckoutServiceTest {

    @Mock
    private OrderService orderService;

    @Mock
    private CheckoutPreparationService checkoutPreparationService;

    @Mock
    private CheckoutFinalizationService checkoutFinalizationService;

    @Mock
    private CheckoutAttemptRepository checkoutAttemptRepository;

    @Mock
    private PaymentsGateway paymentsGateway;

    @Mock
    private CurrentUserProvider currentUserProvider;

    @InjectMocks
    private CheckoutService checkoutService;

    @Test
    void createsOrderBeforePaymentAndFinalizesAttempt() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        stubCurrentUser(user);
        when(orderService.prepareOrder(1L)).thenReturn(Mono.just(prepared));
        CheckoutAttempt attempt = new CheckoutAttempt("attempt-1", 1L);
        attempt.setId(1L);
        when(checkoutPreparationService.prepare(any(CheckoutAttempt.class), any(PreparedOrder.class), eq(1L)))
                .thenReturn(Mono.just(new CheckoutPreparation(attempt, 42L)));
        when(paymentsGateway.pay(eq(1L), eq(2000L), anyString()))
                .thenReturn(Mono.just(new PaymentResult(2000L, 8000L)));
        when(checkoutFinalizationService.finishPaid(anyLong(), anyLong(), anyLong(), any(PaymentResult.class)))
                .thenReturn(Mono.empty());

        CheckoutService.CheckoutResult result = checkoutService.checkout(null).block();

        assertThat(result).isNotNull();
        assertThat(result.orderId()).isEqualTo(42L);
        assertThat(result.attemptId()).isNotBlank();
        verify(paymentsGateway).pay(eq(1L), eq(2000L), anyString());
        verify(checkoutFinalizationService).finishPaid(eq(42L), eq(1L), eq(1L), any(PaymentResult.class));
    }

    @Test
    void marksOrderAndAttemptInsufficientWhenFundsAreInsufficient() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        stubCurrentUser(user);
        when(orderService.prepareOrder(1L)).thenReturn(Mono.just(prepared));
        CheckoutAttempt attempt = new CheckoutAttempt("attempt-1", 1L);
        attempt.setId(1L);
        when(checkoutPreparationService.prepare(any(CheckoutAttempt.class), any(PreparedOrder.class), eq(1L)))
                .thenReturn(Mono.just(new CheckoutPreparation(attempt, 42L)));
        when(paymentsGateway.pay(eq(1L), eq(2000L), anyString()))
                .thenReturn(Mono.error(new InsufficientFundsException()));
        when(checkoutFinalizationService.finishFailure(
                        anyLong(), anyLong(), anyLong(), any(Order.Status.class), any(CheckoutAttempt.Status.class)))
                .thenReturn(Mono.empty());

        assertThatThrownBy(() -> checkoutService.checkout(null).block()).isInstanceOf(InsufficientFundsException.class);

        verify(checkoutFinalizationService)
                .finishFailure(
                        eq(42L),
                        eq(1L),
                        eq(1L),
                        eq(Order.Status.INSUFFICIENT_FUNDS),
                        eq(CheckoutAttempt.Status.INSUFFICIENT_FUNDS));
    }

    @Test
    void marksOrderAndAttemptInsufficientWhenPaymentRequestIsInvalid() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        stubCurrentUser(user);
        when(orderService.prepareOrder(1L)).thenReturn(Mono.just(prepared));
        CheckoutAttempt attempt = new CheckoutAttempt("attempt-1", 1L);
        attempt.setId(1L);
        when(checkoutPreparationService.prepare(any(CheckoutAttempt.class), any(PreparedOrder.class), eq(1L)))
                .thenReturn(Mono.just(new CheckoutPreparation(attempt, 42L)));
        when(paymentsGateway.pay(eq(1L), eq(2000L), anyString()))
                .thenReturn(Mono.error(new InvalidPaymentRequestException("bad amount")));
        when(checkoutFinalizationService.finishFailure(
                        anyLong(), anyLong(), anyLong(), any(Order.Status.class), any(CheckoutAttempt.Status.class)))
                .thenReturn(Mono.empty());

        assertThatThrownBy(() -> checkoutService.checkout(null).block())
                .isInstanceOf(InvalidPaymentRequestException.class);

        verify(checkoutFinalizationService)
                .finishFailure(
                        eq(42L),
                        eq(1L),
                        eq(1L),
                        eq(Order.Status.INVALID_PAYMENT_REQUEST),
                        eq(CheckoutAttempt.Status.INVALID_PAYMENT_REQUEST));
    }

    @Test
    void doesNotCallPaymentsWhenPreparationFails() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        stubCurrentUser(user);
        when(orderService.prepareOrder(1L)).thenReturn(Mono.just(prepared));
        when(checkoutPreparationService.prepare(any(CheckoutAttempt.class), any(PreparedOrder.class), eq(1L)))
                .thenReturn(Mono.error(new IllegalStateException("preparation failed")));

        assertThatThrownBy(() -> checkoutService.checkout(null).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("preparation failed");

        verify(paymentsGateway, never()).pay(anyLong(), anyLong(), anyString());
        verify(orderService, never()).markInsufficientFunds(anyLong());
        verify(checkoutFinalizationService, never())
                .finishPaid(anyLong(), anyLong(), anyLong(), any(PaymentResult.class));
    }

    @Test
    void keepsAttemptActiveForRetryWhenPaymentsAreUnavailable() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        stubCurrentUser(user);
        when(orderService.prepareOrder(1L)).thenReturn(Mono.just(prepared));
        CheckoutAttempt attempt = new CheckoutAttempt("attempt-1", 1L);
        attempt.setId(1L);
        when(checkoutPreparationService.prepare(any(CheckoutAttempt.class), any(PreparedOrder.class), eq(1L)))
                .thenReturn(Mono.just(new CheckoutPreparation(attempt, 42L)));
        when(paymentsGateway.pay(eq(1L), eq(2000L), anyString()))
                .thenReturn(Mono.error(new PaymentsUnavailableException("connection refused")));
        when(checkoutFinalizationService.finishTimeout(anyLong(), anyLong(), anyLong()))
                .thenReturn(Mono.empty());

        assertThatThrownBy(() -> checkoutService.checkout(null).block())
                .isInstanceOfSatisfying(CheckoutRetryException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("payments-unavailable");
                    assertThat(error.getAttemptId()).isNotBlank();
                });

        verify(checkoutFinalizationService).finishTimeout(eq(42L), eq(1L), eq(1L));
    }

    @Test
    void keepsAttemptActiveWhenOrderTimeoutMarkFails() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        stubCurrentUser(user);
        when(orderService.prepareOrder(1L)).thenReturn(Mono.just(prepared));
        CheckoutAttempt attempt = new CheckoutAttempt("attempt-1", 1L);
        attempt.setId(1L);
        when(checkoutPreparationService.prepare(any(CheckoutAttempt.class), any(PreparedOrder.class), eq(1L)))
                .thenReturn(Mono.just(new CheckoutPreparation(attempt, 42L)));
        when(paymentsGateway.pay(eq(1L), eq(2000L), anyString()))
                .thenReturn(Mono.error(new PaymentsUnavailableException("connection refused")));
        when(checkoutFinalizationService.finishTimeout(anyLong(), anyLong(), anyLong()))
                .thenReturn(Mono.empty());

        assertThatThrownBy(() -> checkoutService.checkout(null).block())
                .isInstanceOfSatisfying(CheckoutRetryException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("payments-unavailable");
                    assertThat(error.getAttemptId()).isNotBlank();
                });

        verify(checkoutFinalizationService).finishTimeout(eq(42L), eq(1L), eq(1L));
    }

    @Test
    void reusesAttemptWithoutCreatingSecondOrder() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        CheckoutAttempt existing = attempt(1L, "attempt-9", 1L, CheckoutAttempt.Status.PAYMENT_TIMEOUT, 42L, 2000L);
        stubCurrentUser(user);
        when(checkoutAttemptRepository.findByAttemptId("attempt-9")).thenReturn(Mono.just(existing));
        when(orderService.prepareRetryOrder(42L, 1L, "attempt-9")).thenReturn(Mono.just(prepared));
        when(paymentsGateway.pay(1L, 2000L, "attempt-9")).thenReturn(Mono.just(new PaymentResult(2000L, 8000L)));
        when(checkoutFinalizationService.finishPaid(anyLong(), anyLong(), anyLong(), any(PaymentResult.class)))
                .thenReturn(Mono.empty());

        CheckoutService.CheckoutResult result =
                checkoutService.checkout("attempt-9").block();

        assertThat(result).isNotNull();
        assertThat(result.orderId()).isEqualTo(42L);
        assertThat(result.attemptId()).isEqualTo("attempt-9");
        verify(orderService, never()).prepareOrder(1L);
        verify(checkoutFinalizationService).finishPaid(eq(42L), eq(1L), eq(1L), any(PaymentResult.class));
        verify(paymentsGateway).pay(1L, 2000L, "attempt-9");
    }

    @Test
    void leavesAttemptActiveWhenOrderFinalizationFailsAfterPayment() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        stubCurrentUser(user);
        when(orderService.prepareOrder(1L)).thenReturn(Mono.just(prepared));
        CheckoutAttempt attempt = new CheckoutAttempt("attempt-1", 1L);
        attempt.setId(1L);
        when(checkoutPreparationService.prepare(any(CheckoutAttempt.class), any(PreparedOrder.class), eq(1L)))
                .thenReturn(Mono.just(new CheckoutPreparation(attempt, 42L)));
        when(paymentsGateway.pay(eq(1L), eq(2000L), anyString()))
                .thenReturn(Mono.just(new PaymentResult(2000L, 8000L)));
        when(checkoutFinalizationService.finishPaid(anyLong(), anyLong(), anyLong(), any(PaymentResult.class)))
                .thenReturn(Mono.error(new IllegalStateException("db down")));

        assertThatThrownBy(() -> checkoutService.checkout(null).block()).isInstanceOf(IllegalStateException.class);

        verify(checkoutFinalizationService).finishPaid(eq(42L), eq(1L), eq(1L), any(PaymentResult.class));
    }

    @Test
    void doesNotPayWhenCartIsEmpty() {
        User user = user(1L);
        stubCurrentUser(user);
        when(orderService.prepareOrder(1L)).thenReturn(Mono.error(new EmptyCartException("Cart is empty")));

        assertThatThrownBy(() -> checkoutService.checkout(null).block()).isInstanceOf(EmptyCartException.class);

        verify(paymentsGateway, never()).pay(anyLong(), anyLong(), anyString());
    }

    @Test
    void resumesAttemptWithoutOrderWhenOrderExists() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        CheckoutAttempt existing = new CheckoutAttempt("attempt-9", 1L);
        existing.setId(1L);
        existing.setStatus(CheckoutAttempt.Status.AWAITING_PAYMENT.name());
        existing.setPaymentAmount(2000L);
        stubCurrentUser(user);
        when(checkoutAttemptRepository.findByAttemptId("attempt-9")).thenReturn(Mono.just(existing));
        Order order = new Order(42L, Order.Status.AWAITING_PAYMENT.name(), "attempt-9");
        order.setId(42L);
        when(orderService.findByAttemptId("attempt-9")).thenReturn(Mono.just(order));
        when(orderService.prepareRetryOrder(42L, 1L, "attempt-9")).thenReturn(Mono.just(prepared));
        when(checkoutPreparationService.attachOrder(existing, 42L)).thenReturn(Mono.just(42L));
        when(paymentsGateway.pay(1L, 2000L, "attempt-9")).thenReturn(Mono.just(new PaymentResult(2000L, 8000L)));
        when(checkoutFinalizationService.finishPaid(anyLong(), anyLong(), anyLong(), any(PaymentResult.class)))
                .thenReturn(Mono.empty());

        CheckoutService.CheckoutResult result =
                checkoutService.checkout("attempt-9").block();

        assertThat(result).isNotNull();
        assertThat(result.orderId()).isEqualTo(42L);
        assertThat(result.attemptId()).isEqualTo("attempt-9");
        verify(checkoutPreparationService).attachOrder(existing, 42L);
        verify(checkoutFinalizationService).finishPaid(eq(42L), eq(1L), eq(1L), any(PaymentResult.class));
    }

    @Test
    void restartsAttemptWhenOrderMissingAndNoPayment() {
        User user = user(1L);
        stubCurrentUser(user);
        CheckoutAttempt existing = new CheckoutAttempt("attempt-9", 1L);
        existing.setId(1L);
        existing.setStatus(CheckoutAttempt.Status.AWAITING_PAYMENT.name());
        existing.setPaymentAmount(2000L);
        when(checkoutAttemptRepository.findByAttemptId("attempt-9")).thenReturn(Mono.just(existing));
        when(orderService.findByAttemptId("attempt-9")).thenReturn(Mono.empty());
        when(checkoutAttemptRepository.transitionStatus(
                        eq(1L),
                        eq(CheckoutAttempt.Status.PREPARATION_FAILED.name()),
                        nullable(Long.class),
                        nullable(Long.class),
                        nullable(Long.class),
                        nullable(Long.class),
                        any(List.class)))
                .thenReturn(Mono.just(1));

        assertThatThrownBy(() -> checkoutService.checkout("attempt-9").block())
                .isInstanceOfSatisfying(CheckoutRestartException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("checkout-retry");
                    assertThat(error.getAttemptId()).isEqualTo("attempt-9");
                });
    }

    @Test
    void marksAttemptAsManualReviewWhenOrderMissingButPaymentExists() {
        User user = user(1L);
        stubCurrentUser(user);
        CheckoutAttempt existing =
                attempt(1L, "attempt-legacy", 1L, CheckoutAttempt.Status.AWAITING_PAYMENT, null, 2000L);
        existing.setPaymentBalance(2000L);

        when(checkoutAttemptRepository.findByAttemptId("attempt-legacy")).thenReturn(Mono.just(existing));
        when(orderService.findByAttemptId("attempt-legacy")).thenReturn(Mono.empty());
        when(checkoutAttemptRepository.transitionStatus(
                        eq(1L),
                        eq(CheckoutAttempt.Status.MANUAL_REVIEW.name()),
                        nullable(Long.class),
                        nullable(Long.class),
                        nullable(Long.class),
                        nullable(Long.class),
                        eq(List.of(
                                CheckoutAttempt.Status.AWAITING_PAYMENT.name(),
                                CheckoutAttempt.Status.PAYMENT_TIMEOUT.name()))))
                .thenReturn(Mono.just(1));

        assertThatThrownBy(() -> checkoutService.checkout("attempt-legacy").block())
                .isInstanceOfSatisfying(CheckoutRestartException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("manual-review-required");
                    assertThat(error.getAttemptId()).isEqualTo("attempt-legacy");
                });

        verify(checkoutAttemptRepository)
                .transitionStatus(
                        eq(1L),
                        eq(CheckoutAttempt.Status.MANUAL_REVIEW.name()),
                        nullable(Long.class),
                        nullable(Long.class),
                        nullable(Long.class),
                        nullable(Long.class),
                        eq(List.of(
                                CheckoutAttempt.Status.AWAITING_PAYMENT.name(),
                                CheckoutAttempt.Status.PAYMENT_TIMEOUT.name())));
    }

    @Test
    void timeoutThenInsufficientFunds() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        stubCurrentUser(user);
        CheckoutAttempt existing = new CheckoutAttempt("attempt-9", 1L);
        existing.setId(1L);
        existing.setStatus(CheckoutAttempt.Status.PAYMENT_TIMEOUT.name());
        existing.setOrderId(42L);
        existing.setPaymentAmount(2000L);
        when(checkoutAttemptRepository.findByAttemptId("attempt-9")).thenReturn(Mono.just(existing));
        when(orderService.prepareRetryOrder(42L, 1L, "attempt-9")).thenReturn(Mono.just(prepared));
        when(paymentsGateway.pay(1L, 2000L, "attempt-9")).thenReturn(Mono.error(new InsufficientFundsException()));
        when(checkoutFinalizationService.finishFailure(
                        eq(42L),
                        eq(1L),
                        eq(1L),
                        eq(Order.Status.INSUFFICIENT_FUNDS),
                        eq(CheckoutAttempt.Status.INSUFFICIENT_FUNDS)))
                .thenReturn(Mono.empty());

        assertThatThrownBy(() -> checkoutService.checkout("attempt-9").block())
                .isInstanceOf(InsufficientFundsException.class);

        verify(checkoutFinalizationService)
                .finishFailure(
                        eq(42L),
                        eq(1L),
                        eq(1L),
                        eq(Order.Status.INSUFFICIENT_FUNDS),
                        eq(CheckoutAttempt.Status.INSUFFICIENT_FUNDS));
    }

    @Test
    void timeoutThenInvalidPaymentRequest() {
        User user = user(1L);
        PreparedOrder prepared = preparedOrder();
        stubCurrentUser(user);
        CheckoutAttempt existing = new CheckoutAttempt("attempt-9", 1L);
        existing.setId(1L);
        existing.setStatus(CheckoutAttempt.Status.PAYMENT_TIMEOUT.name());
        existing.setOrderId(42L);
        existing.setPaymentAmount(2000L);
        when(checkoutAttemptRepository.findByAttemptId("attempt-9")).thenReturn(Mono.just(existing));
        when(orderService.prepareRetryOrder(42L, 1L, "attempt-9")).thenReturn(Mono.just(prepared));
        when(paymentsGateway.pay(1L, 2000L, "attempt-9"))
                .thenReturn(Mono.error(new InvalidPaymentRequestException("bad amount")));
        when(checkoutFinalizationService.finishFailure(
                        eq(42L),
                        eq(1L),
                        eq(1L),
                        eq(Order.Status.INVALID_PAYMENT_REQUEST),
                        eq(CheckoutAttempt.Status.INVALID_PAYMENT_REQUEST)))
                .thenReturn(Mono.empty());

        assertThatThrownBy(() -> checkoutService.checkout("attempt-9").block())
                .isInstanceOf(InvalidPaymentRequestException.class);

        verify(checkoutFinalizationService)
                .finishFailure(
                        eq(42L),
                        eq(1L),
                        eq(1L),
                        eq(Order.Status.INVALID_PAYMENT_REQUEST),
                        eq(CheckoutAttempt.Status.INVALID_PAYMENT_REQUEST));
    }

    private void stubCurrentUser(User user) {
        when(currentUserProvider.getCurrentUser()).thenReturn(Mono.just(user));
    }

    private CheckoutAttempt attempt(
            long id, String attemptId, long userId, CheckoutAttempt.Status status, Long orderId, long amount) {
        CheckoutAttempt attempt = new CheckoutAttempt(attemptId, userId);
        attempt.setId(id);
        attempt.setStatus(status.name());
        attempt.setOrderId(orderId);
        attempt.setPaymentAmount(amount);
        return attempt;
    }

    private PreparedOrder preparedOrder() {
        return PreparedOrder.of(List.of(new OrderItem(null, 1L, "Куртка", new BigDecimal("1000"), 2)));
    }

    private User user(long id) {
        User user = new User();
        user.setId(id);
        user.setUsername("user" + id);
        return user;
    }
}
