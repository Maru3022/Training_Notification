<div align="center">

# 🔔 Training Notification Service

**Доставка уведомлений FitFlow через email и подключаемые каналы.**

[FitFlow overview](https://github.com/Maru3022/project-hub) · [GitHub Actions](https://github.com/Maru3022/Training_Notification/actions)

![Java 17](https://img.shields.io/badge/Java-17-orange?logo=openjdk)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.4.13-6DB33F?logo=springboot)
![Kafka](https://img.shields.io/badge/Kafka-3.9.x-231F20?logo=apachekafka)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-persistence-4169E1?logo=postgresql)
![Redis](https://img.shields.io/badge/Redis-cache-DC382D?logo=redis)
![Kubernetes](https://img.shields.io/badge/Kubernetes-Kustomize-326CE5?logo=kubernetes)

</div>

---

## 💡 Назначение

Notification Service принимает события платформы из Kafka, определяет адресата и отправляет сообщения по настроенным каналам. В регистрации пользователя сервис участвует как шаг **NOTIFICATION** распределённой Saga.

Поддерживаемые каналы: email через SMTP; Telegram и Firebase Push подключаются опционально. Получатели и журнал доставки связаны с PostgreSQL, резолвинг пользователя кэшируется в Redis.

## 🧭 Содержание

- [Архитектура](#-архитектура)
- [Что происходит при отправке](#-что-происходит-при-отправке)
- [API и Kafka](#-api-и-kafka)
- [Конфигурация](#-конфигурация)
- [Локальный запуск](#-локальный-запуск)
- [Эксплуатация и ограничения](#-эксплуатация-и-ограничения)
- [Экосистема](#-экосистема-fitflow)

## 🗺 Архитектура

```mermaid
flowchart LR
    Trains[Trains Service] -->|training events| Kafka{{Kafka}}
    Saga[Saga Orchestrator] -->|notification command| Kafka
    Kafka --> Notification[Notification Service]
    Notification --> UserCache[(Redis)]
    Notification --> DB[(PostgreSQL)]
    Notification --> SMTP[Email / SMTP]
    Notification -. optional .-> Telegram[Telegram Bot API]
    Notification -. optional .-> FCM[Firebase Cloud Messaging]
    Notification -->|response via Outbox| Kafka
    Kafka --> Saga
```

## ✉️ Что происходит при отправке

1. Consumer получает событие или команду из Kafka.
2. Сервис определяет пользователя и доступные контактные каналы.
3. Перед отправкой проверяет журнал уведомлений и ключ идемпотентности.
4. Результат обработки фиксируется в PostgreSQL.
5. Ответ Saga сохраняется через **Transactional Outbox** и затем публикуется отдельным процессором.

### Надёжность обработки

- **Идемпотентность:** повторная доставка команды с уже обработанным correlationId / парой sagaId + step не должна создавать дубликат уведомления.
- **Outbox:** ответ оркестратору не отправляется прямой публикацией из бизнес-транзакции.
- **Повторные попытки:** consumer-конфигурация использует exponential backoff и Dead Letter Topic (DLT) для сообщений, которые не удалось обработать.

## 🔌 API и Kafka

### REST

| Метод | Endpoint | Назначение |
|---|---|---|
| POST | `/api/v1/notifications/test-send` | Опубликовать тестовое событие в Kafka для проверки цепочки уведомлений |

> **Важно:** этот endpoint объявлен в контроллере с профилем `dev` и доступен только при активном `SPRING_PROFILES_ACTIVE=dev`. Для него также нужно задать `notification.test-recipient.email`. Это тестовый endpoint, а не публичный production API.

### Kafka topics

| Topic | Направление | Назначение |
|---|---|---|
| training-events, training-topic | Consume | События тренировок |
| user.created | Consume | Синхронизация локальных данных пользователя |
| saga.notification.send | Consume | Команда Saga на отправку |
| saga.notification.compensate | Consume | Компенсирующая команда |
| saga-notification-command | Consume | Команда generic Saga flow |
| saga-notification-response | Produce via Outbox | Ответ оркестратору |

## 🧰 Технологический стек

| Слой | Технологии |
|---|---|
| Runtime | Java 17, Spring Boot 3.4.13 |
| Messaging | Apache Kafka, Spring Kafka, DLT, exponential backoff |
| Data | PostgreSQL, Spring Data JPA, Redis |
| Delivery | Spring Mail / SMTP; Telegram Bot API и Firebase Admin SDK — опционально |
| Templates | Thymeleaf |
| Reliability | Transactional Outbox, idempotency log |
| Tests | JUnit 5, Mockito, Testcontainers |
| Delivery | Docker, Kubernetes, Kustomize |

## ⚙️ Конфигурация

Сервис использует внешнюю конфигурацию. Задайте параметры инфраструктуры через переменные окружения; значения секретов храните в secret manager или GitHub Actions Secrets, а не в репозитории.

<details>
<summary><strong>Основные переменные окружения</strong></summary>

```dotenv
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5433/notification_db
SPRING_DATASOURCE_USERNAME=myuser
SPRING_DATASOURCE_PASSWORD=
SPRING_KAFKA_BOOTSTRAP_SERVERS=localhost:9092
SPRING_DATA_REDIS_HOST=localhost
SPRING_DATA_REDIS_PORT=6380
SPRING_MAIL_USERNAME=
SPRING_MAIL_PASSWORD=
TELEGRAM_ENABLED=false
TELEGRAM_BOT_TOKEN=
FIREBASE_ENABLED=false
MANAGEMENT_SERVER_PORT=8081
```

Пароли, SMTP app-password, bot token и Firebase credentials в README не публикуйте.

</details>

## ⚡ Локальный запуск

### Требования

JDK 17+, Maven Wrapper, PostgreSQL, Redis и Kafka. Для реальной отправки email дополнительно настройте SMTP; для необязательных каналов — соответствующие credentials.

### Сборка и тесты

```bash
./mvnw clean verify
```

### Запуск

```bash
./mvnw spring-boot:run
```

Ожидаемые локальные адреса по текущей документации:

| Компонент | Адрес |
|---|---|
| Notification API | http://localhost:8086 |
| Actuator | http://localhost:8081/actuator/health |
| Prometheus | http://localhost:8081/actuator/prometheus |

## 🧭 Эксплуатация и ограничения

<details>
<summary><strong>Текущий weekly-report сценарий</strong></summary>

В текущей реализации еженедельный отчёт использует фиксированные демонстрационные данные, а не полноценную агрегацию реальной пользовательской активности. Это следует учитывать при демонстрации функциональности.

</details>

Перед запуском проверьте доступность брокера, БД, Redis и настроенных провайдеров доставки. При расследовании ошибок сопоставляйте логи по correlationId и проверяйте DLT.

## 🔗 Экосистема FitFlow

| Репозиторий | Роль |
|---|---|
| [project-hub](https://github.com/Maru3022/project-hub) | Архитектура платформы |
| [API_Gateway](https://github.com/Maru3022/API_Gateway) | Входной HTTP-шлюз |
| [Eureka-server](https://github.com/Maru3022/Eureka-server) | Service discovery |
| [Saga-Orchestrator](https://github.com/Maru3022/Saga-Orchestrator) | Управление Saga |
| [Training-Servive](https://github.com/Maru3022/Training-Servive) | Тренировки и упражнения |
| [Trains-Service](https://github.com/Maru3022/Trains-Service) | Спортивная статистика |
| [Training-Nutrition](https://github.com/Maru3022/Training-Nutrition) | Питание |
| [Recommendation-Service](https://github.com/Maru3022/Recommendation-Service) | Рекомендации |
| [fitflow-local](https://github.com/Maru3022/fitflow-local) | Локальный runtime |

---

<p align="center"><sub>Notification Service · события → правила доставки → внешние каналы</sub></p>
