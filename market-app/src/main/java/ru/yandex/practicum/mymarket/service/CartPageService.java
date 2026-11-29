package ru.yandex.practicum.mymarket.service;

import java.util.Optional;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import ru.yandex.practicum.mymarket.dto.CartPage;
import ru.yandex.practicum.mymarket.dto.CartView;
import ru.yandex.practicum.mymarket.model.CheckoutAttempt;
import ru.yandex.practicum.mymarket.payments.PaymentsGateway;
import ru.yandex.practicum.mymarket.repository.CheckoutAttemptRepository;
import ru.yandex.practicum.mymarket.security.CurrentUserProvider;

@Service
public class CartPageService {

    /** Сообщение о недоступности платежей. */
    public static final String PAYMENTS_UNAVAILABLE_MESSAGE =
            "Сервис платежей недоступен. Оформление заказа временно невозможно.";

    private final CartService cartService;
    private final PaymentsGateway paymentsGateway;
    private final CurrentUserProvider currentUserProvider;
    private final CheckoutAttemptRepository checkoutAttemptRepository;

    public CartPageService(
            CartService cartService,
            PaymentsGateway paymentsGateway,
            CurrentUserProvider currentUserProvider,
            CheckoutAttemptRepository checkoutAttemptRepository) {
        this.cartService = cartService;
        this.paymentsGateway = paymentsGateway;
        this.currentUserProvider = currentUserProvider;
        this.checkoutAttemptRepository = checkoutAttemptRepository;
    }

    public Mono<CartView> getCartView() {
        return currentUserProvider
                .getCurrentUser()
                .switchIfEmpty(Mono.error(new UserNotAuthenticatedException()))
                .flatMap(user -> cartService.getCart(user.getId()).flatMap(cart -> toView(cart, user.getId())));
    }

    private Mono<CartView> toView(CartPage cart, Long userId) {
        return findActiveAttemptId(userId)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(attemptId -> paymentsGateway
                        .getBalance(userId)
                        .map(balance -> new CartView(cart, balance, null, attemptId.orElse(null)))
                        .onErrorResume(error -> Mono.just(
                                new CartView(cart, null, PAYMENTS_UNAVAILABLE_MESSAGE, attemptId.orElse(null)))));
    }

    private Mono<String> findActiveAttemptId(Long userId) {
        return checkoutAttemptRepository
                .findByActiveUserId(userId)
                .filter(attempt -> isResumable(attempt.getStatus()))
                .map(CheckoutAttempt::getAttemptId);
    }

    private boolean isResumable(String status) {
        return CheckoutAttempt.Status.AWAITING_PAYMENT.name().equals(status)
                || CheckoutAttempt.Status.PAYMENT_TIMEOUT.name().equals(status);
    }
}
