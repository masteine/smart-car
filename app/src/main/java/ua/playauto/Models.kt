package ua.playauto

enum class Pid(val title: String, val unit: String, internal val pollIntervalMs: Long = 10_000) {
    RPM("Оберти", "об/хв", 1_000), SPEED("Швидкість", "км/год", 1_000), TEMP("Температура", "°C", 5_000),
    LOAD("Навантаження двигуна", "%"), MAP_PRESSURE("Абсолютний тиск у впуску", "кПа"),
    TIMING("Випередження запалювання", "°"), INTAKE_TEMP("Температура повітря на впуску", "°C"),
    MAF("Масова витрата повітря", "г/с"), THROTTLE("Положення дроселя", "%"),
    RUN_TIME("Час роботи двигуна", "с")
}
internal val primaryPids = setOf(Pid.RPM, Pid.SPEED, Pid.TEMP)

enum class Projection { UNKNOWN, OFF, ON }
enum class Phase { IDLE, WAITING, TESTING, CONNECTING, RECORDING, GRACE }

data class Live(
    val phase: Phase = Phase.IDLE,
    val projection: Projection = Projection.UNKNOWN,
    val elm: String = "Не підключено",
    val message: String = "",
    val lastUtc: Long? = null,
    val values: Map<Pid, Double> = emptyMap(),
    val supported: Set<Pid>? = null,
    val errors: Set<Pid> = emptySet(),
    val source: String = ""
)

data class Settings(
    val elm: String,
    val elmName: String,
    val carDevices: Set<String>,
    val auto: Boolean,
    val elmBle: Boolean = false
)

fun label(code: String): String = when (code) {
    "auto" -> "Автозапис"
    "manual" -> "Ручний старт"
    "demo" -> "Демонстрація"
    "stop" -> "Зупинено вручну"
    "projection" -> "Втрачено проєкцію Android Auto"
    "silence" -> "Немає свіжих даних ECU"
    "restored" -> "Зв’язок відновлено"
    "interrupted" -> "Запис перервано системою"
    "budget" -> "Не отримано показників за 45 с. Перевірте запалювання й повторіть спробу."
    "waiting_timeout" -> "За 90 с проєкція не з’явилася. Перевірте Android Auto."
    "blocked" -> "Новий цикл Android Auto не підтверджено. Почніть запис вручну на стоянці."
    "background" -> "Фоновий старт недоступний. Відкрийте PlayAuto на стоянці."
    "rejected" -> "Система відхилила запуск. Перевірте дозволи та почніть вручну."
    "storage" -> "Помилка збереження. Перевірте вільне місце й перезапустіть застосунок."
    "adapter" -> "Виберіть адаптер ELM327 у налаштуваннях."
    "test_ok" -> "Показник отримано. Для подальшого читання натисніть «Почати вручну»."
    "demo_ok" -> "Демонстраційну поїздку збережено в історії."
    "wake" -> "Підключено Bluetooth автомобіля"
    "projected" -> "Проєкція активна"
    "off" -> "Проєкція відсутня"
    "unknown" -> "Стан проєкції невідомий"
    "service" -> "Сервіс запущено"
    "adapter_linked" -> "Bluetooth підключено. Перевіряємо ELM327…"
    "ecu_search" -> "ELM327 відповів. Очікуємо дані від ECU…"
    "elm_timeout" -> "Bluetooth підключено, але адаптер не відповів на команду налаштування"
    "ecu_timeout" -> "Адаптер відповів, але час пошуку ECU вичерпано. Перевірте запалювання"
    "first" -> "Збережено перший показник"
    "attempt" -> "Спроба підключення ELM327"
    "closed" -> "Сеанс завершено"
    else -> obdLabel(code)
}
