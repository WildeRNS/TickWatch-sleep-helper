# SleepSync — трекінг сну на Wear OS з передачею на телефон

Два застосунки в одному Gradle-проєкті:

- `:wear` — Wear OS-застосунок для **TicWatch Pro 5** (Android 13, API 33). Пише акселерометр і пульсометр,
  рахує стадії сну на годиннику, відправляє готову сесію на телефон.
- `:mobile` — телефонний застосунок (перевірено під Android 15 / LineageOS 22.2). Приймає сесії
  через Wearable Data Layer і показує історію сну.
- `:shared` — спільні моделі й контракт обміну (kotlinx.serialization, шлях `/sleep/session`).

## Як це працює

1. На годиннику: кнопка **«Почати сон»** запускає foreground-сервіс `SleepTrackingService`
   (тип `health`, частковий wake lock, постійне сповіщення).
2. `SensorCollector` слухає акселерометр безперервно (`SENSOR_DELAY_NORMAL`, ~5 Гц) і пульсометр
   **вікнами 60 с кожні 5 хв** — безперервний PPG за ніч садить батарею, а одного вікна на
   5-хвилинний відрізок достатньо для оцінки пульсу.
3. `SleepDetector` (чистий Kotlin, без Android API) ріже ніч на 5-хвилинні відрізки й класифікує:
   | Умова | Стадія |
   |---|---|
   | std руху ≥ 0.30 м/с² | AWAKE |
   | std руху < 0.10 і пульс ≤ медіани сесії − 5 | DEEP |
   | std руху < 0.10 і std пульсу ≥ 4 | REM |
   | std руху < 0.15 | LIGHT |
4. Після **«Зупинити»** будується `SleepSession` (сегменти, пульс, рух) і кладеться в чергу
   `PendingQueue` (SharedPreferences). Далі `SleepSender` шле її через `MessageClient`
   усім підключеним вузлам. Якщо телефона немає — сесія лишається в черзі, кнопка
   «Повторити відправку» дошле пізніше.
5. На телефоні `SleepWearListenerService` (системний `WearableListenerService`) приймає JSON,
   `SleepRepository` зберігає його у `filesDir/sleep_sessions.json`, Compose-екран показує
   тривалість, середній пульс і розподіл стадій.

Сесія коротша за 10 хвилин не зберігається (захист від випадкових натискань).

## Вимоги до середовища

Тулчейн цього профілю (userspace, без sudo):

| Компонент | Версія |
|---|---|
| JDK | Temurin 17.0.21.1 (`~/.local/opt/jdk17`) |
| Android SDK | `~/Android/Sdk`, platform `android-37.2`, build-tools `37.0.0` |
| Gradle | 9.9.3 (wrapper у проєкті) |
| AGP | 9.5.3 |
| Kotlin | 2.5.0 (KGP під AGP built-in Kotlin) |
| Compose for Wear OS | 1.7.2 |
| Health Services client | 1.1.0 (на прошивці годинника є `com.google.android.wearable.healthservices`) |

`local.properties` містить `sdk.dir` і в git не потрапляє.

## Збірка й перевірка

```bash
./gradlew assembleDebug testDebugUnitTest
```

Артефакти:

- `wear/build/outputs/apk/debug/wear-debug.apk`
- `mobile/build/outputs/apk/debug/mobile-debug.apk`

## Встановлення

Годинник (бездротове налагодження вже спаровано, `adb devices` має показати
`adb-...-xPaWqH._adb-tls-connect._tcp`):

```bash
adb install -r wear/build/outputs/apk/debug/wear-debug.apk
adb shell pm grant com.hermes.sleepsync android.permission.BODY_SENSORS
adb shell pm grant com.hermes.sleepsync android.permission.ACTIVITY_RECOGNITION
adb shell pm grant com.hermes.sleepsync android.permission.POST_NOTIFICATIONS
```

Телефон:

```bash
adb install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```

Обидва застосунки мають applicationId `com.hermes.sleepsync` — це нормальна практика для
пари wear+phone (спільний підпис, сумісність Data Layer), але означає, що вони не встановляться
одночасно на один пристрій.

## Обмеження, про які треба знати

- Стадії сну — **евристика** за рухом і пульсом, не медичний прилад. Точність залежить від
  посадки годинника на руці.
- Реальні дані сну можна зібрати лише на фізичному годиннику: емулятор Wear OS не має
  акселерометра й PPG (у проєкті емулятор не використовується).
- Пульс на TicWatch Pro 5 віддається порціями, тому `avgHeartRate` — середнє по вікнах, а не
  безперервний запис.
- Сесія вважається завершеною при натисканні «Зупинити» або втраті процесу: `onDestroy` сервісу
  зберігає часткову сесію, якщо вона вже довша за 10 хвилин.

## Перевірено на живих пристроях (2026-12-09)

| Що | Результат |
|---|---|
| `./gradlew assembleDebug testDebugUnitTest` | BUILD SUCCESSFUL, 4/4 unit-тести детектора зелені |
| Установка на TicWatch Pro 5 (API 33) | успішно, дозволи видано через `pm grant` |
| Збір сенсорів | `SensorCollector: Акселерометр зареєстровано`, PPG-вікна 60 с кожні 5 хв |
| Сесія 11:11–11:22 | 3453 відліки руху, 169 пульсу, 2 сегменти |
| Сесія 11:29–11:39 | 3312 відліків руху, 143 пульсу, 2 сегменти, середній пульс 61 уд/хв |
| Відправка | `SleepSender: надіслано на Yura: 38564` |
| Приймання на телефоні (Android 15) | `SleepRepository: Збережено сесію …, всього 2`, файл 13.7 КБ |
| UI телефону | картки за 9 грудня 11:29 і 11:11 з тривалістю, пульсом і смугами стадій |

Реальних нічних даних ще немає — сесії по 10 хвилин збирались удень, коли власник рухався,
тому в них домінує AWAKE/LIGHT. Для першої справжньої ночі: запустити «Почати сон» перед сном
і «Зупинити» вранці.

## Відомі дефекти, виправлені під час перевірки

- `stopSelf()` одразу після запуску відправки скасовував `lifecycleScope` → сесія лишалась у
  черзі (`JobCancellationException`). Тепер завершення йде у власному `CoroutineScope`, сервіс
  гаситься лише після відправки.
- Лічильник черги в UI стартував з нуля в новому процесі → кнопка «Повторити відправку» не
  зʼявлялась. Тепер читається з диска при старті.

