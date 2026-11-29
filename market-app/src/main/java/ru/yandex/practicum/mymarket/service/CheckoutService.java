package ru.yandex.practicum.mymarket.service;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import ru.yandex.practicum.mymarket.model.CheckoutAttempt;
import ru.yandex.practicum.mymarket.model.Order;
import ru.yandex.practicum.mymarket.model.User;
import ru.yandex.practicum.mymarket.payments.AttemptConflictException;
import ru.yandex.practicum.mymarket.payments.CheckoutRestartException;
import ru.yandex.practicum.mymarket.payments.InsufficientFundsException;
import ru.yandex.practicum.mymarket.payments.InvalidPaymentRequestException;
import ru.yandex.practicum.mymarket.payments.PaymentsGateway;
import ru.yandex.practicum.mymarket.payments.PaymentsUnavailableException;
import ru.yandex.practicum.mymarket.repository.CheckoutAttemptRepository;
import ru.yandex.practicum.mymarket.security.CurrentUserProvider;

/**
 * Оформление покупки с одной активной попыткой на пользователя.
 *
 * <p>Заказ создаётся до платежа и сохраняется при отказе или таймауте. Повтор
 * после таймаута приходит с тем же attemptId: сервис платежей гарантирует
 * одно списание на идентификатор попытки, а CAS-переходы не дают продвинуть
 * состояние дважды.
 */
@Service
public class CheckoutService {

    /**
     * Результат оформления: заказ и попытка, с которой можно повторить платёж.
     *
     * @param orderId идентификатор созданного заказа
     * @param attemptId идентификатор попытки оплаты
     */
    public record CheckoutResult(Long orderId, String attemptId) {}

    private static final Logger LOG = LoggerFactory.getLogger(CheckoutService.class);

    private final OrderService orderService;
    private final CheckoutAttemptRepository checkoutAttemptRepository;
    private final CheckoutPreparationService checkoutPreparationService;
    private final CheckoutFinalizationService checkoutFinalizationService;
    private final PaymentsGateway paymentsGateway;
    private final CurrentUserProvider currentUserProvider;

    public CheckoutService(
            OrderService orderService,
            CheckoutAttemptRepository checkoutAttemptRepository,
            CheckoutPreparationService checkoutPreparationService,
            CheckoutFinalizationService checkoutFinalizationService,
            PaymentsGateway paymentsGateway,
            CurrentUserProvider currentUserProvider) {
        this.orderService = orderService;
        this.checkoutAttemptRepository = checkoutAttemptRepository;
        this.checkoutPreparationService = checkoutPreparationService;
        this.checkoutFinalizationService = checkoutFinalizationService;
        this.paymentsGateway = paymentsGateway;
        this.currentUserProvider = currentUserProvider;
    }

    /**
     * Оформляет покупку, продолжая переданную попытку или создавая новую.
     *
     * @param attemptId идентификатор попытки после таймаута или null
     * @return идентификатор заказа и попытки
     */
    public Mono<CheckoutResult> checkout(String attemptId) {
        return currentUserProvider
                .getCurrentUser()
                .switchIfEmpty(Mono.error(UserNotAuthenticatedException::new))
                .flatMap(user -> findRequestedAttempt(user, attemptId)
                        .flatMap(existing -> resumeAttempt(user, existing))
                        .switchIfEmpty(Mono.defer(() -> findActiveResumableAttempt(user)
                                .flatMap(existing -> resumeAttempt(user, existing))
                                .switchIfEmpty(Mono.defer(() ->
                                        startAttempt(user, UUID.randomUUID().toString()))))));
    }

    private Mono<CheckoutAttempt> findRequestedAttempt(User user, String attemptId) {
        if (attemptId == null || attemptId.isBlank()) {
            return Mono.empty();
        }
        return checkoutAttemptRepository.findByAttemptId(attemptId).flatMap(existing -> {
            if (!Objects.equals(existing.getUserId(), user.getId()) || !isResumable(existing.getStatus())) {
                LOG.warn(
                        "Игнорирую устаревший или чужой attemptId={}, userId={}, status={}",
                        attemptId,
                        user.getId(),
                        existing.getStatus());
                return Mono.empty();
            }
            return Mono.just(existing);
        });
    }

    private Mono<CheckoutAttempt> findActiveResumableAttempt(User user) {
        return checkoutAttemptRepository
                .findByActiveUserId(user.getId())
                .filter(existing -> isResumable(existing.getStatus()));
    }

    private Mono<CheckoutResult> startAttempt(User user, String attemptId) {
        return checkoutPreparationService
                .prepareNewAttempt(user.getId(), attemptId)
                .flatMap(preparation ->
                        payAndFinish(user, preparation.attempt(), preparation.orderId(), preparation.total()))
                .onErrorResume(DuplicateKeyException.class, error -> handleDuplicate(user, attemptId, error));
    }

    private Mono<CheckoutResult> handleDuplicate(User user, String attemptId, DuplicateKeyException error) {
        String constraint = constraintName(error);
        if (constraint == null) {
            return Mono.error(error);
        }
        if (constraint.contains("uq_checkout_attempt_id")) {
            return checkoutAttemptRepository
                    .findByAttemptId(attemptId)
                    .flatMap(existing -> resumeAttempt(user, existing))
                    .switchIfEmpty(Mono.error(error));
        }
        if (constraint.contains("uq_checkout_active_user")) {
            return checkoutAttemptRepository
                    .findByActiveUserId(user.getId())
                    .flatMap(existing -> resumeAttempt(user, existing))
                    .switchIfEmpty(Mono.error(error));
        }
        return Mono.error(error);
    }

    private Mono<CheckoutResult> resumeAttempt(User user, CheckoutAttempt existing) {
        if (!Objects.equals(existing.getUserId(), user.getId())) {
            return Mono.error(new AttemptConflictException("Checkout attempt belongs to another user"));
        }
        if (!isResumable(existing.getStatus())) {
            return Mono.error(new AttemptConflictException("Checkout attempt is already finalized"));
        }
        if (existing.getOrderId() == null) {
            return orderService
                    .findByAttemptId(existing.getAttemptId())
                    .flatMap(order -> orderService
                            .prepareRetryOrder(order.getId(), user.getId(), existing.getAttemptId())
                            .flatMap(prepared -> {
                                if (existing.getPaymentAmount() != null
                                        && existing.getPaymentAmount() != prepared.total()) {
                                    return Mono.error(new AttemptConflictException("Checkout amount has changed"));
                                }
                                return checkoutPreparationService
                                        .attachOrder(existing, order.getId())
                                        .flatMap(ignored ->
                                                payAndFinish(user, existing, order.getId(), prepared.total()));
                            }))
                    .switchIfEmpty(Mono.defer(() -> {
                        if (existing.getPaymentBalance() != null) {
                            LOG.error(
                                    "MANUAL_REVIEW_REQUIRED: attemptId={}, userId={}, paymentAmount={}, "
                                            + "paymentBalance={}",
                                    existing.getAttemptId(),
                                    existing.getUserId(),
                                    existing.getPaymentAmount(),
                                    existing.getPaymentBalance());
                            return checkoutAttemptRepository
                                    .transitionStatus(
                                            existing.getId(),
                                            CheckoutAttempt.Status.MANUAL_REVIEW.name(),
                                            null,
                                            null,
                                            null,
                                            null,
                                            List.of(
                                                    CheckoutAttempt.Status.AWAITING_PAYMENT.name(),
                                                    CheckoutAttempt.Status.PAYMENT_TIMEOUT.name()))
                                    .flatMap(updated -> {
                                        if (updated == null || updated == 0) {
                                            return Mono.error(new AttemptConflictException(
                                                    "Checkout attempt is no longer resumable"));
                                        }
                                        return Mono.error(new CheckoutRestartException(
                                                existing.getAttemptId(), "manual-review-required", null));
                                    });
                        }
                        return checkoutAttemptRepository
                                .transitionStatus(
                                        existing.getId(),
                                        CheckoutAttempt.Status.PREPARATION_FAILED.name(),
                                        null,
                                        null,
                                        null,
                                        null,
                                        List.of(
                                                CheckoutAttempt.Status.AWAITING_PAYMENT.name(),
                                                CheckoutAttempt.Status.PAYMENT_TIMEOUT.name()))
                                .flatMap(updated -> {
                                    if (updated == null || updated == 0) {
                                        return Mono.error(new AttemptConflictException(
                                                "Checkout attempt is no longer resumable"));
                                    }
                                    return Mono.error(new CheckoutRestartException(
                                            existing.getAttemptId(), "checkout-retry", null));
                                });
                    }));
        }
        return orderService
                .prepareRetryOrder(existing.getOrderId(), user.getId(), existing.getAttemptId())
                .flatMap(prepared -> {
                    if (existing.getPaymentAmount() != null && existing.getPaymentAmount() != prepared.total()) {
                        return Mono.error(new AttemptConflictException("Checkout amount has changed"));
                    }
                    return payAndFinish(user, existing, existing.getOrderId(), prepared.total());
                });
    }

    private Mono<CheckoutResult> payAndFinish(User user, CheckoutAttempt attempt, Long orderId, long amount) {
        return paymentsGateway
                .pay(user.getId(), amount, attempt.getAttemptId())
                .flatMap(result -> checkoutFinalizationService
                        .finishPaid(orderId, attempt.getId(), user.getId(), result)
                        .thenReturn(new CheckoutResult(orderId, attempt.getAttemptId())))
                .onErrorResume(
                        InsufficientFundsException.class,
                        error -> checkoutFinalizationService
                                .finishFailure(
                                        orderId,
                                        attempt.getId(),
                                        user.getId(),
                                        Order.Status.INSUFFICIENT_FUNDS,
                                        CheckoutAttempt.Status.INSUFFICIENT_FUNDS)
                                .then(Mono.error(error)))
                .onErrorResume(
                        InvalidPaymentRequestException.class,
                        error -> checkoutFinalizationService
                                .finishFailure(
                                        orderId,
                                        attempt.getId(),
                                        user.getId(),
                                        Order.Status.INVALID_PAYMENT_REQUEST,
                                        CheckoutAttempt.Status.INVALID_PAYMENT_REQUEST)
                                .then(Mono.error(error)))
                .onErrorResume(
                        PaymentsUnavailableException.class,
                        error -> checkoutFinalizationService
                                .finishTimeout(orderId, attempt.getId(), user.getId())
                                .then(Mono.error(new CheckoutRetryException(
                                        attempt.getAttemptId(), "payments-unavailable", error))));
    }

    private boolean isResumable(String status) {
        return CheckoutAttempt.Status.AWAITING_PAYMENT.name().equals(status)
                || CheckoutAttempt.Status.PAYMENT_TIMEOUT.name().equals(status);
    }

    private String constraintName(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String normalized = message.toUpperCase(Locale.ROOT);
                if (normalized.contains("UQ_CHECKOUT_ATTEMPT_ID")) {
                    return "uq_checkout_attempt_id";
                }
                if (normalized.contains("UQ_CHECKOUT_ACTIVE_USER")) {
                    return "uq_checkout_active_user";
                }
            }
            current = current.getCause();
        }
        return null;
    }
}
