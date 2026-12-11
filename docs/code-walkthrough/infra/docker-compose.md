# 🐳 Code Walkthrough: `docker-compose.yml`

> **Исходный код:** [`docker-compose.yml`](../../../docker-compose.yml)
> **Цель файла:** Описать и поднять одной командой (`docker compose up -d`) всю локальную инфраструктуру проекта (`PostgreSQL 16` и `Redis 7`) с сохранением данных между перезапусками контейнеров и без конфликта портов.

---

## 🏗️ 1. Архитектурный обзор: как устроена локальная инфраструктура

```text
[Ваше Spring Boot приложение (IntelliJ IDEA / localhost:8080)]
       │                                        │
       ├──► localhost:5433 ──(проброс)──► [Контейнер ticket_booking_postgres :5432] ──► Volume: postgres_data
       │                                         ▲
       │                                  (внутренняя сеть Docker Compose)
       │                                         ▼
       └──► localhost:6379 ──(проброс)──► [Контейнер ticket_booking_redis    :6379] ──► Volume: redis_data
```

---

## 🔍 2. Построчный разбор конфигурации

### Шаг 1. Верхний уровень и устаревший атрибут `version`

```yaml
version: '3.8'
services:
```

<details>
<summary>📄 <b>Показать разбор: что такое services и почему version: '3.8' больше не нужен</b></summary>

1. **`version: '3.8'`** — наследие старого Docker Compose V1 (написанного на Python), где версия схемы определяла доступные поля.
    * В современном **Docker Compose V2** (который используется сейчас на Windows/macOS и в GitHub Actions `ubuntu-latest`) это поле считается устаревшим (`obsolete`) и при запуске выводит предупреждение в консоль. Файл будет работать абсолютно идентично, если эту строчку удалить.
2. **`services:`** — корневая секция, в которой описываются все контейнеры (сервисы), входящие в состав вашего окружения. При запуске Docker Compose автоматически создаёт для них общую изолированную виртуальную сеть (`ticket-booking-service_default`), где контейнеры видят друг друга по именам сервисов (`postgres` и `redis`).

</details>

---

### Шаг 2. Сервис базы данных `postgres` (`PostgreSQL 16`)

```yaml
  postgres:
    image: postgres:16-alpine
    container_name: ticket_booking_postgres
    environment:
      POSTGRES_DB: ticket_db
      POSTGRES_USER: postgres
      POSTGRES_PASSWORD: password
    ports:
      - "5433:5432"
    volumes:
      - postgres_data:/var/lib/postgresql/data
```

<details>
<summary>🐘 <b>Показать разбор: зачем тег -alpine, проброс портов 5433:5432 и как работает POSTGRES_DB</b></summary>

1. **`image: postgres:16-alpine`** — указывает Docker, какой образ скачать из Docker Hub.
    * Суффикс **`-alpine`** означает, что образ собран на базе сверхлёгкого Linux Alpine (~80 МБ вместо ~400 МБ у стандартного Debian-образа), поэтому он быстрее скачивается и занимает меньше места на диске.
    * Версия зафиксирована строго на `16` (совпадает с `AbstractIntegrationTest`), чтобы избежать неожиданных сюрпризов от тега `:latest`.
2. **`container_name: ticket_booking_postgres`** — задаёт фиксированное человекочитаемое имя контейнера вместо случайного (вроде `ticket-booking-service-postgres-1`), чтобы к нему было удобно обращаться в командах (`docker logs ticket_booking_postgres`).
3. **`environment:` (переменные инициализации):**
    * Официальный образ PostgreSQL читает эти переменные **только при самом первом запуске**, когда папка данных `/var/lib/postgresql/data` ещё пустая: создаёт суперпользователя `postgres` с паролем `password` и пустую базу `ticket_db`.
    * *Подводный камень:* если позже поменять `POSTGRES_PASSWORD` в `docker-compose.yml` и просто перезапустить контейнер, пароль **не изменится**, так как БД уже инициализирована внутри volume `postgres_data` (потребуется `docker compose down -v`).
4. **`ports: - "5433:5432"`** — проброс портов по схеме `"ПОРТ_НА_ХОСТЕ:ПОРТ_В_КОНТЕЙНЕРЕ"`.
    * Внутри контейнера PostgreSQL слушает свой стандартный порт `5432`.
    * На вашей машине (Windows/Linux) он открыт на порту **`5433`**, чтобы не конфликтовать с локально установленным PostgreSQL (если он уже занимает стандартный порт `5432`). Именно поэтому в `application.yml` указан порт `5433`.
5. **`volumes: - postgres_data:/var/lib/postgresql/data`** — монтирование именованного тома (*Named Volume*).
    * Контейнеры в Docker по своей природе **эфемерны**: при выполнении `docker compose down` вся внутренняя файловая система контейнера уничтожается.
    * Привязка папки `/var/lib/postgresql/data` к внешнему тому `postgres_data` сохраняет таблицы и миграции Liquibase на диске даже после удаления и пересоздания контейнера.

</details>

---

### Шаг 3. Сервис координатора и кэша `redis` (`Redis 7` + AOF)

```yaml
  redis:
    image: redis:7-alpine
    container_name: ticket_booking_redis
    ports:
      - "6379:6379"
    command: redis-server --appendonly yes
    volumes:
      - redis_data:/data
```

<details>
<summary>⚡ <b>Показать разбор: зачем нужна команда --appendonly yes (AOF vs RDB) и том /data</b></summary>

1. **`image: redis:7-alpine` и `ports: - "6379:6379"`:**
   Поднимает легковесный Redis 7 и пробрасывает его стандартный порт `6379` на вашу локальную машину.
2. **`command: redis-server --appendonly yes` (Персистентность данных в Redis):**
    * По умолчанию Redis держит все данные исключительно в оперативной памяти (RAM) и лишь изредка делает фоновые снимки диска (**RDB snapshots** — раз в несколько минут/часов). При резкой остановке контейнера последние ключи идемпотентности (`idempotency:payment:*`) могли бы потеряться.
    * Флаг **`--appendonly yes`** включает режим **AOF (Append-Only File)**: каждая операция записи (`SET`, `DEL`, `HINCRBY`) дописывается в специальный журнал на диске (`appendonly.aof`). При перезапуске контейнера Redis автоматически проигрывает этот журнал и восстанавливает все ключи.
3. **`volumes: - redis_data:/data`:**
   Папка `/data` внутри контейнера — это рабочая директория Redis, куда он сохраняет файлы AOF и RDB. Именованный том `redis_data` сохраняет эти файлы между перезапусками.

</details>

---

### Шаг 4. Объявление томов на уровне проекта (`volumes`)

```yaml
volumes:
  postgres_data:
  redis_data:
```

<details>
<summary>💾 <b>Показать разбор: зачем объявлять тома внизу файла и как их очищать</b></summary>

1. **Зачем нужна корневая секция `volumes:`:**
   В синтаксисе Docker Compose любой именованный том, упомянутый внутри сервисов (`postgres_data` и `redis_data`), обязан быть явно задекларирован в корневой секции `volumes:` (иначе `docker compose config` выдаст ошибку валидации).
2. **Управление жизненным циклом данных:**
    * `docker compose down` — останавливает и удаляет контейнеры и сеть, **сохраняя** `postgres_data` и `redis_data`.
    * `docker compose down -v` — удаляет контейнеры **вместе с томами** (полезно, когда нужно начисто перенакатить миграции Liquibase с нуля).

</details>