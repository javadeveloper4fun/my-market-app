package ru.yandex.practicum.mymarket.dto;

/**
 * Форма покупки: необязательный идентификатор попытки после таймаута.
 */
public class BuyForm {

    private String attemptId;

    public String getAttemptId() {
        return attemptId;
    }

    public void setAttemptId(String attemptId) {
        this.attemptId = attemptId;
    }
}
