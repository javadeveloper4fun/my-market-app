package ru.yandex.practicum.mymarket.service;

import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;
import ru.yandex.practicum.mymarket.model.CheckoutAttempt;
import ru.yandex.practicum.mymarket.payments.AttemptConflictException;
import ru.yandex.practicum.mymarket.repository.CheckoutAttemptRepository;

/**
 * Подготовка покупки: попытка, заказ и связь между ними в одной локальной транзакции.
 * Если любой из шагов завершится ошибкой, вся подготовка откатывается, платёж не вызывается.
 */
@Service
@Transactional(readOnly = true)
public class CheckoutPreparationService {

    public record CheckoutPreparation(CheckoutAttempt attempt, Long orderId) {}

    private final CheckoutAttemptRepository checkoutAttemptRepository;
    private final OrderService orderService;

    public CheckoutPreparationService(CheckoutAttemptRepository checkoutAttemptRepository, OrderService orderService) {
        this.checkoutAttemptRepository = checkoutAttemptRepository;
        this.orderService = orderService;
    }

    @Transactional
    public Mono<CheckoutPreparation> prepare(CheckoutAttempt attempt, PreparedOrder prepared, Long userId) {
        return checkoutAttemptRepository
                .save(attempt)
                .flatMap(saved -> orderService
                        .createAwaitingOrder(prepared, userId, saved.getAttemptId())
                        .flatMap(orderId ->
                                attachOrder(saved, orderId).map(ignored -> new CheckoutPreparation(saved, orderId))));
    }

    public Mono<Long> attachOrder(CheckoutAttempt attempt, Long orderId) {
        return checkoutAttemptRepository
                .attachOrderIfNull(attempt.getId(), orderId)
                .flatMap(updated -> {
                    if (updated == null || updated == 0) {
                        return checkoutAttemptRepository
                                .findById(attempt.getId())
                                .flatMap(fresh -> Objects.equals(fresh.getOrderId(), orderId)
                                        ? Mono.just(orderId)
                                        : Mono.error(
                                                new AttemptConflictException("Checkout attempt has another order")));
                    }
                    return Mono.just(orderId);
                });
    }
}
