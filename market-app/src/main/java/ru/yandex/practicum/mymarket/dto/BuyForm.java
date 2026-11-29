package ru.yandex.practicum.mymarket.dto;

/**
 * Форма покупки: необязательный идентификатор попытки после таймаута.
 *
 * <p>Класс намеренно реализован как JavaBean, а не record: {@code @ModelAttribute}
 * в WebFlux связывает поля form-data через сеттеры. Переход на record требует
 * отдельной проверки механизма биндинга.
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
