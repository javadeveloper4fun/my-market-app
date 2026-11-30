package ru.yandex.practicum.mymarket.payments;

/**
 * Ошибка оформления, при которой попытка не может быть продолжена автоматически,
 * но пользователь может начать новую покупку.
 *
 * <p>Несет идентификатор попытки и код ошибки для редиректа в корзину.
 */
public class CheckoutRestartException extends RuntimeException {

    private final String attemptId;
    private final String errorCode;

    public CheckoutRestartException(String attemptId, String errorCode, Throwable cause) {
        super(errorCode, cause);
        this.attemptId = attemptId;
        this.errorCode = errorCode;
    }

    public String getAttemptId() {
        return attemptId;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
