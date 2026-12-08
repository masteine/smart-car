# PlayAuto M0 · базова збірка та Room v1

Перевірено 7 грудня 2026 року на PlayAuto 0.3.1 (`versionCode=6`), Gradle 8.13, Homebrew OpenJDK 17.0.19, AGP 8.13.2, Kotlin 2.2.0, KSP 2.2.0-2.0.2, Room 2.8.5, Android SDK Platform 36 і Build Tools 35.0.0. Для локального запуску використано `JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home` і `ANDROID_HOME=$HOME/Library/Android/sdk`. Тут SDK мав AVD-шаблони `api30`, `api31`, `BatteryLab_API_33` і `api34`. Для M0 створено нові тимчасові профілі з установлених ARM64-образів Google APIs 30 та 34. Робочі профілі й дані користувача не використовувалися.

## Збірки debug і demo

`./gradlew :app:assembleDebug :app:assembleDemo :app:lintDebug :app:testDebugUnitTest --rerun-tasks` завершилася успішно, Gradle виконав усі 93 задачі. APK зібрано як `ua.playauto.debug` і `ua.playauto.demo`.

| APK | SHA-256 |
|---|---|
| `app/build/outputs/apk/debug/app-debug.apk` | `23db282446f867a2faef8ec9badc9503099d1760188f17f9414998bd36c7cbbb` |
| `app/build/outputs/apk/demo/app-demo.apk` | `3e7ea76725f4511c747726da5d9379a77c54b7de6e594832807a36a9a81ee83d` |

## Lint

`:app:lintDebug` завершилася успішно. У `app/build/reports/lint-results-debug.html` — 0 помилок і 7 попереджень про `usesPermissionFlags` до API 31 та новіші версії інструментів або залежностей.

## JVM-тести

`:app:testDebugUnitTest` — 42 пройшли, 0 пропущено, 0 невдач. XML-звіти в `app/build/test-results/testDebugUnitTest/`.

## Інструментальні тести

`:app:connectedDebugAndroidTest` запущено з `ANDROID_SERIAL` окремо на кожному з двох тимчасових AVD. Підрахунок за XML-звітами інструментальних тестів.

| Середовище | Пройшли | Пропущено | Невдачі |
|---|---:|---:|---:|
| Android 11, API 30 | 7 | 2 | 0 |
| Android 14, API 34 | 6 | 3 | 0 |

Дві ролі `BleRadioTest` вмикаються аргументом `elmRadio`. Сценарій `configuredCarDevicesWakeRecordingOnlyWhenAutomaticConnectionIsEnabled` виконується лише на API ≤30. Android-результати характеризують емулятори.

Обидві ролі `BleRadioTest` також пройшли окремо на двох тимчасових API 34 AVD зі спільним віртуальним радіо. На кожному AVD встановили debug APK і test APK та ввімкнули Bluetooth. Через `adb shell am instrument -w` запустили `ua.playauto.BleRadioTest#syntheticElmPeripheral` з `-e elmRadio peripheral`. Після запису `Test peripheral ready` у logcat запустили `ua.playauto.BleRadioTest#findAndReadSyntheticElm` з `-e elmRadio client` на другому AVD. На кожному отримано `OK (1 test)`.

## Історична база й схема

| Артефакт | SHA-256 |
|---|---|
| [SQLite v1](../app/src/androidTest/assets/fixtures/playauto-0.3.1-room-v1.db) | `5e000145438eed7cfe681934336dff7bd22c4feba654ac9e9dd9db28bcf8e839` |
| [Схема Room v1](../app/schemas/ua.playauto.TripDatabase/1.json) | `738f3df0b10b945d9483fc1f1a53a083b33354210ef25dbfc2a7996ed374e4fd` |
| `fixtures/playauto-0.3.1-room-source.tar.gz` | `da3c28274aa3478a1ec20ca22accaa35aaad667523f8ce734656c4376bcb413e` |

Файл (44 КіБ) створено на API 30 через `Room.databaseBuilder` і незмінений `TripRepository` 0.3.1. Генератор `ExportRoomV1FixtureTest.kt` викликає `begin`, `sample`, `event` і `finish` із фіксованими синтетичними значеннями. Він закриває Room у режимі `TRUNCATE` перед копіюванням. Два виклики `recover()` виконано на окремому файлі, а експорт містить відкриту поїздку. Залежних файлів `-wal`, `-shm` чи `-journal` немає.

Архів містить вихідний код, wrapper і конфігурацію, потрібні для відтворення після зміни схеми. У цьому архіві ввімкнено `exportSchema` і додано аргумент KSP `room.schemaLocation`. KSP згенерував `1.json` із сутностей v1. Файли `TripDatabase_Impl.kt` і `TripDao_Impl.kt` у базовій збірці та збірці генератора збіглися байт у байт. [Експорт схем Room](https://developer.android.com/training/data-storage/room/migrating-db-versions#export-schemas)

Збірка з розпакованого архіву відтворила БД байт у байт на API 30 і `1.json` байт у байт. На API 34 збігся повний SQL-дамп, а SHA-256 SQLite-файлу відрізнявся. БД в assets інструментального APK збігається з опублікованою fixture байт у байт.

### Відтворення з локального архіву

Для цього сценарію потрібна локальна копія архіву `docs/fixtures/playauto-0.3.1-room-source.tar.gz`. Виконати з кореня проєкту з налаштованими `JAVA_HOME`, `ANDROID_HOME` і `M0_SERIAL`, де `M0_SERIAL` вказує на окремий тестовий емулятор. M0 використовував чистий ARM64 AVD `playauto_m0_api30` з образом `system-images;android-30;google_apis;arm64-v8a`. За наявності кешованих залежностей збірка також працює з `--offline`.

```sh
workspace=$(mktemp -d)
tar -xzf docs/fixtures/playauto-0.3.1-room-source.tar.gz -C "$workspace"
cd "$workspace/playauto-0.3.1-room-source"
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb="$ANDROID_HOME/platform-tools/adb"
"$adb" -s "$M0_SERIAL" emu avd name
"$adb" -s "$M0_SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
"$adb" -s "$M0_SERIAL" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
"$adb" -s "$M0_SERIAL" shell am instrument -w \
  -e class ua.playauto.ExportRoomV1FixtureTest -e exportRoomV1 true \
  ua.playauto.debug.test/androidx.test.runner.AndroidJUnitRunner
```

Після `OK (1 test)` витягти файл із приватного каталогу тестової збірки `ua.playauto.debug`. JSON буде в `app/schemas/ua.playauto.TripDatabase/1.json` розпакованого проєкту.

```sh
"$adb" -s "$M0_SERIAL" exec-out run-as ua.playauto.debug \
  cat files/playauto-0.3.1-room-v1.db > "$workspace/playauto-0.3.1-room-v1.db"
sqlite3 -readonly -header -column "$workspace/playauto-0.3.1-room-v1.db" <<'SQL'
PRAGMA user_version;
PRAGMA integrity_check;
PRAGMA foreign_key_check;
SELECT id, identity_hash FROM room_master_table;
SELECT * FROM Trip ORDER BY id;
SELECT * FROM Sample ORDER BY tripId, sequence;
SELECT id, tripId, offsetMs, kind, reason FROM TripEvent ORDER BY id;
SQL
```

### Перевірена структура та рядки

`user_version = 1`, `integrity_check = ok`, `foreign_key_check` повертає 0 рядків, а рядок `room_master_table.id=42` містить `1b6989a0bf7db560c028bb2ad8e56157`, як у JSON v1. Обидва зовнішні ключі `Sample.tripId` і `TripEvent.tripId` вказують на `Trip.id` із `ON DELETE CASCADE`. Первинний ключ `Sample` — `(tripId, sequence)`. Автолічильники `Trip` та `TripEvent` дорівнюють `2` і `4`.

| `Trip.id` | `startedAtUtc` (мс) | `endedAtUtc` (мс) | `durationMs` | `startSource` | `status` | `endReason` | `openSlot` | `count` | `gaps` | `rpm / speed / temp` |
|---:|---:|---:|---:|---|---|---|---:|---:|---:|---|
| 1 | 1769896795000 | 1769896805000 | 10000 | `auto` | `completed` | `stop` | `NULL` | 5 | 1 | `NULL / 36 / 84` |
| 2 | 1769929200000 | `NULL` | 2250 | `manual` | `recording` | `NULL` | 1 | 2 | 1 | `800 / 0 / NULL` |

| `Sample.tripId` | `sequence` | `offsetMs` | `pid` | `value` | `unit` |
|---:|---:|---:|---|---:|---|
| 1 | 0 | 0 | `SPEED` | 36 | км/год |
| 1 | 1 | 1000 | `SPEED` | 36 | км/год |
| 1 | 2 | 9000 | `SPEED` | 36 | км/год |
| 1 | 3 | 10000 | `SPEED` | 36 | км/год |
| 1 | 4 | 10000 | `TEMP` | 84 | °C |
| 2 | 0 | 0 | `RPM` | 800 | об/хв |
| 2 | 1 | 2250 | `SPEED` | 0 | км/год |

| `TripEvent.id` | `tripId` | `offsetMs` | `kind` | `reason` |
|---:|---:|---:|---|---|
| 1 | 1 | 1000 | `gap` | `projection` |
| 2 | 1 | 9000 | `resume` | `restored` |
| 3 | 1 | 10000 | `end` | `stop` |
| 4 | 2 | 2250 | `gap` | `silence` |

### Передача в M1

У тесті M1.1 скопіювати `fixtures/playauto-0.3.1-room-v1.db` з assets інструментального APK до ізольованого шляху, відкрити через Room із зареєстрованою міграцією `1 → 2` і перевірити рядки вище та рівно один активний автомобіль. Викликати `recover()` двічі після перевірки стану міграції. Очікується єдина нова подія `(id=5, tripId=2, offsetMs=2250, kind=end, reason=interrupted)` і `Trip.id=2` зі `status=interrupted`, `endReason=interrupted`, `endedAtUtc=1769929202250` і `openSlot=NULL`. Ці очікування перевірено на v1. Перевірка v2 починається в M1. Для схем наступних версій M1 використовує `app/schemas` або налаштовує Room на цей каталог. [Перевірка міграцій Room](https://developer.android.com/training/data-storage/room/migrating-db-versions#test)

## Шкали, календар і джерела пробігу

- Для нового обліку пробігу та показів одометра M0 фіксує цілі метри (три десяткові знаки для км). Обсяг пального — цілі мілілітри. Ціну за літр зберігати в десятитисячних основної одиниці валюти (наприклад `78,1250 грн/л` → `781250`). Фактично сплачені суми, знижки й витрати зберігати в мінімальних одиницях відповідної валюти. Суми різних валют агрегувати окремо. Для обчислень використовувати десяткову арифметику, округлення `HALF_UP` застосовувати під час виведення з потрібною точністю.
- Час подій і показів — UTC epoch у мілісекундах, локальні дати ТО — календарні дати. Зафіксувати одну IANA-зону авто, спочатку із системної зони телефона. Межі звіту — `[початок першої місцевої доби, початок місцевої доби після кінцевої дати)`. Тривалість поїздок береться з монотонних відліків.
- Ручний показ і перевірений показ одометра від авто — фактичні опори. Оцінка зі швидкості — окреме джерело, яке додає покриті відрізки лише поза інтервалами між сумісними фактичними опорами. Інтерполяцію на межі періоду позначати як оцінку. Підтримка PID одометра потребує польового підтвердження для конкретного ECU. GPS лишається майбутнім джерелом.
- Відсутній вимір зберігати як відсутній. «Немає даних» для діапазону без достатнього покриття і підтверджений нуль — різні стани. Показувати покриття та джерело там, де доступні оцінки. Розриви телеметрії зменшують покриття.

## Чеки та польове обладнання

У матеріалах M0 доступно 0 реальних чеків. Для M3 потрібен щонайменше один читабельний знеособлений зразок від кожної з мереж OKKO, WOG, UPG, SOCAR і BRSM та від іншої АЗС. Приклади низької якості та з пропущеними полями потрібні для окремих сценаріїв. Для кожного отриманого зразка зафіксувати еталонні мережу, літри й фактично сплачену суму, а перед додаванням вилучити персональні ідентифікатори, платіжні реквізити та ідентифікатори, закодовані в QR чи штрихкоді.

Під час M0 фізичних пристроїв у ADB не було. Доступність Realme 6 Pro, Passat NMS 2018 2.0 TSI, магнітоли та ELM327 для спільного сеансу M5 не підтверджено. Польовий A1–A6 — `not_run`, підтримка потрібних PID на фізичному ECU не підтверджена. У [польовому протоколі](field-tests.md) збережено попередні перевірки телефона та лабораторний BLE-сеанс.
