package ru.yandex.practicum.mymarket.service;

import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;
import ru.yandex.practicum.mymarket.model.CheckoutAttempt;
import ru.yandex.practicum.mymarket.model.Order;
import ru.yandex.practicum.mymarket.payments.AttemptConflictException;
import ru.yandex.practicum.mymarket.payments.PaymentResult;
import ru.yandex.practicum.mymarket.repository.CheckoutAttemptRepository;
import ru.yandex.practicum.mymarket.repository.OrderRepository;

/**
 * Финализация покупки после ответа платёжного шлюза.
 * Один короткий @Transactional-метод согласованно обновляет заказ, попытку и корзину,
 * проверяет количество изменённых строк и при 0 строк перечитывает состояние.
 */
@Service
@Transactional(readOnly = true)
public class CheckoutFinalizationService {

    private final OrderRepository orderRepository;
    private final CheckoutAttemptRepository checkoutAttemptRepository;
    private final OrderService orderService;

    public CheckoutFinalizationService(
            OrderRepository orderRepository,
            CheckoutAttemptRepository checkoutAttemptRepository,
            OrderService orderService) {
        this.orderRepository = orderRepository;
        this.checkoutAttemptRepository = checkoutAttemptRepository;
        this.orderService = orderService;
    }

    @Transactional
    public Mono<Void> finishPaid(long orderId, Long attemptId, Long userId, PaymentResult result) {
        return orderService
                .finalizePaidOrder(orderId, userId)
                .flatMap(orderFinalizedNow -> checkoutAttemptRepository
                        .transitionStatus(
                                attemptId,
                                CheckoutAttempt.Status.PAID.name(),
                                null,
                                orderId,
                                result.amount(),
                                result.balance(),
                                List.of(
                                        CheckoutAttempt.Status.AWAITING_PAYMENT.name(),
                                        CheckoutAttempt.Status.PAYMENT_TIMEOUT.name()))
                        .flatMap(attemptUpdated -> {
                            if (attemptUpdated == null || attemptUpdated == 0) {
                                return checkoutAttemptRepository
                                        .findById(attemptId)
                                        .flatMap(attempt -> {
                                            if (CheckoutAttempt.Status.PAID
                                                    .name()
                                                    .equals(attempt.getStatus())) {
                                                return Mono.empty();
                                            }
                                            return Mono.error(new AttemptConflictException(
                                                    "Attempt is already finalized differently"));
                                        });
                            }
                            return Mono.empty();
                        })
                        .then(Mono.defer(() -> orderFinalizedNow ? Mono.empty() : Mono.empty())));
    }

    @Transactional
    public Mono<Void> finishTimeout(long orderId, Long attemptId, Long userId) {
        return orderService
                .markPaymentTimeout(orderId)
                .flatMap(orderTimedOutNow -> checkoutAttemptRepository
                        .transitionStatus(
                                attemptId,
                                CheckoutAttempt.Status.PAYMENT_TIMEOUT.name(),
                                userId,
                                null,
                                null,
                                null,
                                List.of(
                                        CheckoutAttempt.Status.AWAITING_PAYMENT.name(),
                                        CheckoutAttempt.Status.PAYMENT_TIMEOUT.name()))
                        .flatMap(attemptUpdated -> {
                            if (attemptUpdated == null || attemptUpdated == 0) {
                                return checkoutAttemptRepository
                                        .findById(attemptId)
                                        .flatMap(attempt -> {
                                            if (CheckoutAttempt.Status.PAYMENT_TIMEOUT
                                                    .name()
                                                    .equals(attempt.getStatus())) {
                                                return Mono.empty();
                                            }
                                            return Mono.error(new AttemptConflictException(
                                                    "Attempt is already finalized differently"));
                                        });
                            }
                            return Mono.empty();
                        }));
    }

    @Transactional
    public Mono<Void> finishFailure(
            long orderId, Long attemptId, Long userId, Order.Status orderStatus, CheckoutAttempt.Status attemptStatus) {
        return orderService
                .markFailure(orderId, orderStatus.name())
                .flatMap(orderUpdated -> {
                    if (orderUpdated == null || !Boolean.TRUE.equals(orderUpdated)) {
                        return orderRepository.findById(orderId).flatMap(order -> {
                            if (Order.Status.PAID.name().equals(order.getStatus())) {
                                return Mono.error(
                                        new AttemptConflictException("Order already paid, cannot convert to refusal"));
                            }
                            return Mono.empty();
                        });
                    }
                    return Mono.empty();
                })
                .then(checkoutAttemptRepository
                        .transitionStatus(
                                attemptId,
                                attemptStatus.name(),
                                null,
                                null,
                                null,
                                null,
                                List.of(
                                        CheckoutAttempt.Status.AWAITING_PAYMENT.name(),
                                        CheckoutAttempt.Status.PAYMENT_TIMEOUT.name()))
                        .flatMap(attemptUpdated -> {
                            if (attemptUpdated == null || attemptUpdated == 0) {
                                return checkoutAttemptRepository
                                        .findById(attemptId)
                                        .flatMap(attempt -> {
                                            if (attemptStatus.name().equals(attempt.getStatus())) {
                                                return Mono.empty();
                                            }
                                            return Mono.error(new AttemptConflictException(
                                                    "Attempt is already finalized differently"));
                                        });
                            }
                            return Mono.empty();
                        }));
    }
}
