package ru.yandex.practicum.mymarket.model;

import java.time.LocalDateTime;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

/**
 * Попытка оформления заказа (checkout attempt).
 *
 * <p>Одна активная попытка на пользователя — инвариант, защищающий от двойного
 * списания при параллельных нажатиях «Купить» в двух вкладках. Активность
 * помечается заполненным {@code active_user_id}; после финализации попытки
 * (оплате, отказе или неудачной подготовке) поле обнуляется и уникальный индекс
 * освобождает место для следующей попытки. При таймауте попытка остаётся
 * активной: повтор той же кнопки продолжает её с тем же attemptId.
 *
 * <p>Терминальные статусы: {@code PAID}, {@code INSUFFICIENT_FUNDS},
 * {@code INVALID_PAYMENT_REQUEST}, {@code PREPARATION_FAILED} и
 * {@code MANUAL_REVIEW}. Первые три означают завершённую оплату или отказ и
 * имеют связанный заказ; {@code PREPARATION_FAILED} заказа не имеет — это
 * восстановление после неудачной подготовки, после которого
 * {@code active_user_id} обнуляется и новая покупка снова разрешена.
 * {@code MANUAL_REVIEW} означает, что оплата прошла, но заказ не найден:
 * попытка закрывается, {@code active_user_id} обнуляется, а случай передаётся
 * в ручную проверку. Переходы в отказ разрешены из {@code AWAITING_PAYMENT}
 * и {@code PAYMENT_TIMEOUT}; {@code PAID} в отказ не переводится.
 *
 * <p>Все переходы статуса выполняются условным UPDATE
 * {@code WHERE id = :id AND status = :expectedStatus} (оптимистичный CAS),
 * поэтому параллельные потоки не могут продвинуть одну попытку дважды.
 */
@Table("checkout_attempts")
@NoArgsConstructor
@Getter
@Setter
@EqualsAndHashCode(of = "id")
public class CheckoutAttempt {

    public enum Status {
        /** Ожидает оплаты. */
        AWAITING_PAYMENT,
        /** Оплата выполнена. */
        PAID,
        /** Недостаточно средств для оплаты. */
        INSUFFICIENT_FUNDS,
        /** Платёжный шлюз был недоступен. */
        PAYMENT_TIMEOUT,
        /** Некорректный платёжный запрос (отклонён платёжным сервисом). */
        INVALID_PAYMENT_REQUEST,
        /** Подготовка покупки не завершилась (заказ не создан). */
        PREPARATION_FAILED,
        /** Ручная проверка: оплата прошла, но заказа нет. */
        MANUAL_REVIEW,
    }

    @Id
    private Long id;

    private String attemptId;

    private Long userId;

    private Long activeUserId;

    private String status;

    private Long orderId;

    private Long paymentAmount;

    private Long paymentBalance;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    public CheckoutAttempt(String attemptId, Long userId) {
        this.attemptId = attemptId;
        this.userId = userId;
        this.activeUserId = userId;
        this.status = Status.AWAITING_PAYMENT.name();
        this.createdAt = LocalDateTime.now();
        this.updatedAt = LocalDateTime.now();
    }
}
