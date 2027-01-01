<div align="center">

# 🔔 Training Notification Service

**Событийные уведомления FitFlow — от Kafka-события до канала доставки**

[![Java](https://img.shields.io/badge/Java-17-orange?logo=openjdk)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0.10-brightgreen?logo=springboot)](https://spring.io/projects/spring-boot)
[![Spring Cloud](https://img.shields.io/badge/Spring%20Cloud-2025.1.5-6DB33F?logo=spring)](https://spring.io/projects/spring-cloud)
[![Kafka](https://img.shields.io/badge/Apache%20Kafka-event%20driven-231F20?logo=apachekafka)](https://kafka.apache.org/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-persistence-4169E1?logo=postgresql)](https://www.postgresql.org/)
[![Redis](https://img.shields.io/badge/Redis-cache-DC382D?logo=redis)](https://redis.io/)
[![CI](https://github.com/Maru3022/Training_Notification/actions/workflows/workflow.yml/badge.svg?branch=security%2Ffitflow-runtime-cve-patch-20261222)](https://github.com/Maru3022/Training_Notification/actions/workflows/workflow.yml)
[![Security](https://github.com/Maru3022/Training_Notification/actions/workflows/security.yml/badge.svg?branch=security%2Ffitflow-runtime-cve-patch-20261222)](https://github.com/Maru3022/Training_Notification/actions/workflows/security.yml)

[FitFlow overview](https://github.com/Maru3022/project-hub) · [Workflow runs](https://github.com/Maru3022/Training_Notification/actions) · [Открытый PR](https://github.com/Maru3022/Training_Notification/pull/15)

</div>

---

## Навигация

- [Ответственность сервиса](#-ответственность-сервиса)
- [Схема взаимодействия](#-схема-взаимодействия)
- [Надёжность обработки](#-надёжность-обработки)
- [Kafka-контракты](#-kafka-контракты)
- [REST API](#-rest-api)
- [Запуск и тестирование](#-запуск-и-тестирование)
- [Настройки доставки](#-настройки-доставки)

## 🎯 Ответственность сервиса

Notification Service преобразует внутренние события платформы в уведомления для пользователя. Канал доставки выбирается по конфигурации и доступности соответствующих контактов.

- Email через SMTP.
- Telegram и Firebase Cloud Messaging — дополнительные каналы при включённой и настроенной интеграции.
- Синхронизация локальной информации о пользователях по событиям.
- Участие в пользовательской Saga: приветственное уведомление и ответ оркестратору.
- Журнал обработанных уведомлений для защиты от повторной отправки.

## 🗺️ Схема взаимодействия

~~~mermaid
flowchart LR
    Trains[Trains / Training] -->|training events| Kafka[(Kafka)]
    Users[User lifecycle] -->|user.created| Kafka
    Saga[Saga Orchestrator] -->|notification command| Kafka
    Kafka --> Consumer[Notification consumers]
    Consumer --> Idempotency[Idempotency check]
    Idempotency --> Log[(PostgreSQL notification log)]
    Consumer --> Redis[(Redis user lookup cache)]
    Consumer --> Delivery{Enabled channel}
    Delivery --> Email[SMTP email]
    Delivery --> Telegram[Telegram]
    Delivery --> Push[Firebase push]
    Consumer --> Outbox[(Transactional Outbox)]
    Outbox -->|saga response| Kafka
~~~

## 🛡️ Надёжность обработки

| Механизм | Для чего нужен |
|---|---|
| Idempotency log | Повторная доставка Kafka-сообщения не должна приводить к повторной отправке одного и того же уведомления |
| Transactional Outbox | Ответ Saga сначала сохраняется в БД в рамках транзакции, затем публикуется отдельным процессором |
| Retry + backoff | Временные ошибки повторяются с увеличением интервала |
| Dead Letter Topic | Сообщения, которые не удалось обработать после повторов, можно изолировать для последующего разбора |
| Redis cache | Ускоряет разрешение пользовательских контактных данных |

В коде присутствуют два пути обработки Saga-команд. Их топики и payload-контракты не следует смешивать: проверяйте соответствующий listener и конфигурацию перед публикацией новых событий.

## 📨 Kafka-контракты

| Топик | Направление | Назначение |
|---|---|---|
| **training-events**, **training-topic** | Consume | События тренировок |
| **user.created** | Consume | Локальная синхронизация данных пользователя |
| **saga.notification.send** | Consume | Команда отправить уведомление |
| **saga.notification.compensate** | Consume | Компенсационный сценарий Saga |
| **saga-notification-command** | Consume | Альтернативный Saga command flow |
| **saga-notification-response** | Produce через Outbox | Результат обработки команды |

Названия топиков — часть интеграционного контракта. При изменении схемы события обновляйте producer, consumer и integration tests согласованно.

## 🌐 REST API

Сервис преимущественно управляется через Kafka. REST API ограничен служебными сценариями.

| Метод | Endpoint | Назначение |
|---|---|---|
| POST | **/api/v1/notifications/test-send** | Публикация тестового события для проверки цепочки уведомлений |

Документация API и доступность Actuator endpoints определяются конфигурацией приложения.

## 🚀 Запуск и тестирование

**Требования:** JDK 17, Docker для PostgreSQL/Redis/Kafka, Maven Wrapper.

~~~bash
git clone https://github.com/Maru3022/Training_Notification.git
cd Training_Notification

# Сборка и все доступные тесты
./mvnw clean verify

# Локальный запуск
./mvnw spring-boot:run
~~~

Типовые локальные адреса из конфигурации проекта:

| Компонент | Адрес |
|---|---|
| Notification API | **http://localhost:8086** |
| Actuator | **http://localhost:8081/actuator/health** |
| Prometheus metrics | **http://localhost:8081/actuator/prometheus** |

Для локального режима должны быть доступны зависимости, перечисленные в конфигурации Spring. Подробности портов и переменных сверяйте с активным профилем.

<details>
<summary><strong>Пример локальной конфигурации — без реальных секретов</strong></summary>

~~~dotenv
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5433/notification_db
SPRING_DATASOURCE_USERNAME=local_user
SPRING_DATASOURCE_PASSWORD=replace-locally
SPRING_KAFKA_BOOTSTRAP_SERVERS=localhost:9092
SPRING_DATA_REDIS_HOST=localhost
SPRING_DATA_REDIS_PORT=6380

TELEGRAM_ENABLED=false
FIREBASE_ENABLED=false
SPRING_MAIL_USERNAME=
SPRING_MAIL_PASSWORD=
~~~

Параметры — ориентир для local environment. Используйте точные ключи из application configuration; значения SMTP, Telegram и Firebase не коммитьте.

</details>

## 🔐 Настройки доставки

- Email требует корректно настроенного SMTP account.
- Telegram и Firebase не обязательны для базового запуска, если выключены в конфигурации.
- Не добавляйте пароли приложений, bot tokens или service-account JSON в README, .env или Git.
- Для проверки доставки используйте отдельные тестовые адреса и тестовые аккаунты.

## 🔗 Смежные компоненты

- [Saga Orchestrator](https://github.com/Maru3022/Saga-Orchestrator) — инициирует Saga-команды.
- [Trains Service](https://github.com/Maru3022/Trains-Service) — источник тренировочных событий.
- [Training Service](https://github.com/Maru3022/Training-Servive) — тренировочные данные и доменные события.
- [Nutrition Service](https://github.com/Maru3022/Training-Nutrition) — соседний бизнес-сервис.
- [Eureka Server](https://github.com/Maru3022/Eureka-server) — service discovery.

---

<sub>FitFlow Notification Service · Event-driven delivery · Transactional Outbox · Kafka</sub>


## Текущая конфигурация сборки

| Параметр | Версия в текущем `main` |
|---|---|
| Java | 17 |
| Spring Boot | 4.0.10 |
| Spring Cloud | 2025.1.5 |

Источник истины для этих значений — `pom.xml` текущей ветки. Интеграционный runtime FitFlow может закреплять отдельный проверенный commit сервиса в `fitflow-local/runtime-manifest.json`; такой pin не меняет версию default branch этого репозитория.
