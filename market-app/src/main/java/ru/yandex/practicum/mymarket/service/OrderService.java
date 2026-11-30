package ru.yandex.practicum.mymarket.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import ru.yandex.practicum.mymarket.dto.OrderDto;
import ru.yandex.practicum.mymarket.model.CartItem;
import ru.yandex.practicum.mymarket.model.Item;
import ru.yandex.practicum.mymarket.model.Order;
import ru.yandex.practicum.mymarket.model.Order.Status;
import ru.yandex.practicum.mymarket.model.OrderItem;
import ru.yandex.practicum.mymarket.payments.AttemptConflictException;
import ru.yandex.practicum.mymarket.repository.CartItemRepository;
import ru.yandex.practicum.mymarket.repository.ItemRepository;
import ru.yandex.practicum.mymarket.repository.OrderItemRepository;
import ru.yandex.practicum.mymarket.repository.OrderRepository;

/**
 * Заказы покупателя и их оформление.
 *
 * <p>Все операции выполняются в контексте конкретного пользователя ({@code userId}).
 * Страницы заказов собираются двумя запросами: идентификаторы заказов и
 * позиции по ним. Раньше для этого служил {@code left join fetch} с
 * {@code distinct}, где {@code distinct} маскировал размножение строки заказа по
 * числу позиций.
 *
 * <p>Тема 4/11 «Реактивный доступ к данным в Spring Data R2DBC», раздел
 * «Декларативное управление транзакциями через {@code @Transactional}»:
 * {@code @Transactional} работает за счёт бина {@code R2dbcTransactionManager} —
 * на реактивном стеке менеджер транзакций другой, блокирующий
 * {@code DataSourceTransactionManager} не подходит. Транзакция открывается при
 * подписке на {@code Mono} и закрывается по его завершении.
 */
@Service
@Transactional(readOnly = true)
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final CartItemRepository cartItemRepository;
    private final ItemRepository itemRepository;

    public OrderService(
            OrderRepository orderRepository,
            OrderItemRepository orderItemRepository,
            CartItemRepository cartItemRepository,
            ItemRepository itemRepository) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.cartItemRepository = cartItemRepository;
        this.itemRepository = itemRepository;
    }

    /**
     * Возвращает все заказы пользователя.
     *
     * <p>Заказы сортируются по идентификатору убыванию: {@code id} автоинкрементный,
     * поэтому свежие заказы — первыми.
     *
     * @param userId идентификатор пользователя
     * @return список заказов с позициями
     */
    public Mono<List<OrderDto>> getOrders(Long userId) {
        return orderRepository
                .findAllByUserIdOrderByIdDesc(userId)
                .collectList()
                .flatMap(orders -> {
                    if (orders.isEmpty()) {
                        return Mono.just(List.of());
                    }
                    List<Long> ids = orders.stream().map(Order::getId).toList();
                    Map<Long, String> statuses =
                            orders.stream().collect(Collectors.toMap(Order::getId, Order::getStatus));
                    return orderItemRepository
                            .findAllByOrderIdIn(ids)
                            .collectList()
                            .map(items -> toOrderDtos(ids, statuses, items));
                });
    }

    /**
     * Возвращает один заказ пользователя.
     *
     * @param id     идентификатор заказа
     * @param userId идентификатор пользователя
     * @return заказ с позициями или ошибка, если заказа нет или он чужой
     */
    public Mono<OrderDto> getOrder(long id, Long userId) {
        return orderRepository
                .findByIdAndUserId(id, userId)
                .switchIfEmpty(Mono.error(() -> new OrderNotFoundException(id)))
                .flatMap(order -> orderItemRepository
                        .findAllByOrderIdIn(List.of(order.getId()))
                        .collectList()
                        .map(items -> OrderDto.of(order.getId(), items, order.getStatus())));
    }

    /**
     * Готовит заказ из корзины пользователя, но не сохраняет его.
     *
     * <p>Между подготовкой и сохранением выполняется оплата. Если бы оплата
     * вызывалась внутри транзакции, внешний HTTP-запрос удерживал бы соединение
     * с базой всё время ожидания ответа платежного сервиса.
     *
     * @param userId идентификатор пользователя
     * @return снимок заказа с зафиксированными ценами и суммой
     */
    public Mono<PreparedOrder> prepareOrder(Long userId) {
        return cartItemRepository.findAllSortedByUserId(userId).collectList().flatMap(cartItems -> {
            if (cartItems.isEmpty()) {
                return Mono.error(new EmptyCartException("Cart is empty"));
            }
            return snapshot(cartItems).map(PreparedOrder::of);
        });
    }

    /**
     * Готовит повтор оплаты по уже созданному заказу.
     *
     * @param orderId   идентификатор заказа
     * @param userId    идентификатор пользователя
     * @param attemptId идентификатор попытки оформления
     * @return снимок позиций заказа
     */
    public Mono<PreparedOrder> prepareRetryOrder(long orderId, Long userId, String attemptId) {
        return orderRepository
                .findByIdAndUserId(orderId, userId)
                .switchIfEmpty(Mono.error(() -> new OrderNotFoundException(orderId)))
                .flatMap(order -> {
                    if (!Objects.equals(attemptId, order.getAttemptId())) {
                        return Mono.error(new AttemptConflictException("Order belongs to another attempt"));
                    }
                    return orderItemRepository
                            .findAllByOrderId(orderId)
                            .collectList()
                            .map(PreparedOrder::of);
                });
    }

    /**
     * Находит заказ по идентификатору попытки оформления.
     *
     * @param attemptId идентификатор попытки
     * @return заказ или пустой результат
     */
    public Mono<Order> findByAttemptId(String attemptId) {
        return orderRepository.findByAttemptId(attemptId);
    }

    /**
     * Создаёт заказ до платежа: он остаётся в базе при отказе или таймауте.
     *
     * @param prepared  подготовленный заказ
     * @param userId    идентификатор пользователя — владельца заказа
     * @param attemptId идентификатор попытки оформления
     * @return идентификатор созданного заказа
     */
    @Transactional
    public Mono<Long> createAwaitingOrder(PreparedOrder prepared, Long userId, String attemptId) {
        return saveOrderWithItems(prepared.items(), userId, Status.AWAITING_PAYMENT.name(), attemptId);
    }

    /**
     * Подтверждает оплату заказа и списывает купленное из корзины только один раз.
     *
     * @param orderId идентификатор заказа
     * @param userId  идентификатор пользователя — владельца заказа
     * @return {@code true}, если статус переведён в PAID; {@code false}, если заказ уже оплачен
     */
    @Transactional
    public Mono<Boolean> finalizePaidOrder(long orderId, Long userId) {
        return orderRepository
                .transitionStatus(
                        orderId,
                        Status.PAID.name(),
                        List.of(Status.AWAITING_PAYMENT.name(), Status.PAYMENT_TIMEOUT.name()))
                .flatMap(updated -> {
                    if (updated == null || updated == 0) {
                        return Mono.just(false);
                    }
                    return orderItemRepository
                            .findAllByOrderId(orderId)
                            .collectList()
                            .flatMap(items -> Flux.fromIterable(items)
                                    .concatMap(item -> cartItemRepository
                                            .decreaseCount(item.getItemId(), item.getCount(), userId)
                                            .then(cartItemRepository.deleteIfEmpty(item.getItemId(), userId)))
                                    .then(Mono.just(true)));
                });
    }

    /**
     * Отмечает ожидающий заказ как заказ с недостаточными средствами.
     * Переход разрешён из {@code AWAITING_PAYMENT} или {@code PAYMENT_TIMEOUT}.
     *
     * @param orderId идентификатор заказа
     * @return {@code true}, если статус переведён
     */
    @Transactional
    public Mono<Boolean> markInsufficientFunds(long orderId) {
        return orderRepository
                .transitionStatus(
                        orderId,
                        Status.INSUFFICIENT_FUNDS.name(),
                        List.of(Status.AWAITING_PAYMENT.name(), Status.PAYMENT_TIMEOUT.name()))
                .map(updated -> updated != null && updated > 0);
    }

    /**
     * Отмечает ожидающий заказ как заказ с неопределённым результатом оплаты.
     * Переход разрешён из {@code AWAITING_PAYMENT} или {@code PAYMENT_TIMEOUT}.
     *
     * @param orderId идентификатор заказа
     * @return {@code true}, если статус переведён
     */
    @Transactional
    public Mono<Boolean> markPaymentTimeout(long orderId) {
        return orderRepository
                .transitionStatus(
                        orderId,
                        Status.PAYMENT_TIMEOUT.name(),
                        List.of(Status.AWAITING_PAYMENT.name(), Status.PAYMENT_TIMEOUT.name()))
                .map(updated -> updated != null && updated > 0);
    }

    /**
     * Отмечает ожидающий заказ как заказ с некорректным платёжным запросом.
     * Переход разрешён из {@code AWAITING_PAYMENT} или {@code PAYMENT_TIMEOUT}.
     *
     * @param orderId идентификатор заказа
     * @return {@code true}, если статус переведён
     */
    @Transactional
    public Mono<Boolean> markInvalidPaymentRequest(long orderId) {
        return orderRepository
                .transitionStatus(
                        orderId,
                        Status.INVALID_PAYMENT_REQUEST.name(),
                        List.of(Status.AWAITING_PAYMENT.name(), Status.PAYMENT_TIMEOUT.name()))
                .map(updated -> updated != null && updated > 0);
    }

    /**
     * Отмечает ожидающий заказ терминальным статусом отказа.
     * Переход разрешён из {@code AWAITING_PAYMENT} или {@code PAYMENT_TIMEOUT}.
     *
     * @param orderId идентификатор заказа
     * @param status  терминальный статус отказа
     * @return {@code true}, если статус переведён
     */
    @Transactional
    public Mono<Boolean> markFailure(long orderId, String status) {
        return orderRepository
                .transitionStatus(
                        orderId, status, List.of(Status.AWAITING_PAYMENT.name(), Status.PAYMENT_TIMEOUT.name()))
                .map(updated -> updated != null && updated > 0);
    }

    /**
     * Сохраняет заказ и его позиции.
     *
     * @param items     позиции заказа без идентификатора заказа
     * @param userId    идентификатор пользователя — владельца заказа
     * @param status    начальный статус заказа
     * @param attemptId идентификатор попытки оформления или null
     * @return идентификатор созданного заказа
     */
    private Mono<Long> saveOrderWithItems(List<OrderItem> items, Long userId, String status, String attemptId) {
        return orderRepository
                .save(new Order(userId, status, attemptId))
                .flatMap(order -> Flux.fromIterable(items)
                        .concatMap(item -> {
                            item.setOrderId(order.getId());
                            return orderItemRepository.save(item);
                        })
                        .then(Mono.just(order.getId())));
    }

    /**
     * Собирает снимок позиций: товары уходят в заказ с теми же названием, ценой
     * и количеством, а не ссылкой на каталог. Идентификатор заказа пока пуст —
     * его проставит {@link #saveOrderWithItems} после вставки заказа.
     *
     * @param cartItems позиции корзины
     * @return позиции заказа в том же порядке
     */
    private Mono<List<OrderItem>> snapshot(List<CartItem> cartItems) {
        List<Long> itemIds = cartItems.stream().map(CartItem::getItemId).toList();
        return itemRepository.findAllById(itemIds).collectList().map(items -> {
            Map<Long, Item> byId = items.stream().collect(Collectors.toMap(Item::getId, Function.identity()));
            List<OrderItem> orderItems = new ArrayList<>(cartItems.size());
            for (CartItem cartItem : cartItems) {
                Item item = byId.get(cartItem.getItemId());
                if (item == null) {
                    throw new ItemNotFoundException(cartItem.getItemId());
                }
                orderItems.add(
                        new OrderItem(null, item.getId(), item.getTitle(), item.getPrice(), cartItem.getCount()));
            }
            return orderItems;
        });
    }

    /**
     * Раскладывает позиции по заказам и собирает список DTO в порядке заказов.
     *
     * @param ids      идентификаторы заказов в порядке выдачи
     * @param statuses статусы заказов по идентификаторам
     * @param items    позиции заказов
     * @return список заказов
     */
    private List<OrderDto> toOrderDtos(List<Long> ids, Map<Long, String> statuses, List<OrderItem> items) {
        Map<Long, List<OrderItem>> byOrder = items.stream().collect(Collectors.groupingBy(OrderItem::getOrderId));
        return ids.stream()
                .map(id -> OrderDto.of(id, byOrder.getOrDefault(id, List.of()), statuses.get(id)))
                .toList();
    }
}
