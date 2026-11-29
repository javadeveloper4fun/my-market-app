package ru.yandex.practicum.mymarket.service;

import java.util.List;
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

    public record CheckoutPreparation(CheckoutAttempt attempt, Long orderId, long total) {}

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
                        .flatMap(orderId -> attachOrder(saved, orderId)
                                .map(ignored -> new CheckoutPreparation(saved, orderId, prepared.total()))));
    }

    /**
     * Резервирует активную попытку и готовит заказ в одной транзакции.
     *
     * <p>Попытка вставляется до чтения корзины: уникальный индекс по
     * {@code active_user_id} не даёт двум параллельным запросам создать два
     * оплачиваемых снимка одной корзины. Любая ошибка подготовки откатывает и
     * попытку, и заказ.
     *
     * @param userId    идентификатор пользователя
     * @param attemptId идентификатор новой попытки
     * @return подготовленная попытка, заказ и сумма
     */
    @Transactional
    public Mono<CheckoutPreparation> prepareNewAttempt(Long userId, String attemptId) {
        CheckoutAttempt attempt = new CheckoutAttempt(attemptId, userId);
        return checkoutAttemptRepository
                .save(attempt)
                .flatMap(saved -> orderService
                        .prepareOrder(userId)
                        .flatMap(prepared -> checkoutAttemptRepository
                                .transitionStatus(
                                        saved.getId(),
                                        CheckoutAttempt.Status.AWAITING_PAYMENT.name(),
                                        saved.getActiveUserId(),
                                        null,
                                        prepared.total(),
                                        null,
                                        List.of(CheckoutAttempt.Status.AWAITING_PAYMENT.name()))
                                .flatMap(updated -> {
                                    if (updated == null || updated == 0) {
                                        return Mono.error(new AttemptConflictException(
                                                "Checkout attempt is no longer resumable"));
                                    }
                                    saved.setPaymentAmount(prepared.total());
                                    return orderService
                                            .createAwaitingOrder(prepared, userId, attemptId)
                                            .flatMap(orderId -> attachOrder(saved, orderId)
                                                    .map(ignored ->
                                                            new CheckoutPreparation(saved, orderId, prepared.total())));
                                })));
    }

    /**
     * Привязывает заказ к попытке.
     *
     * <p>Метод вызывается из {@link CheckoutService#checkout(String)} через
     * прокси, поэтому {@code @Transactional} открывает write-транзакцию даже
     * при вызове из read-only контекста. При внутреннем вызове из
     * {@link #prepareNewAttempt(Long, String)} аннотация не применяется, но
     * write-транзакция уже открыта вызывающим методом.
     *
     * @param attempt попытка оплаты
     * @param orderId идентификатор заказа
     * @return идентификатор привязанного заказа
     */
    @Transactional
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
