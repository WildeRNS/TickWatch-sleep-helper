# TicWatch sleep helper

[![build](https://github.com/WildeRNS/TickWatch-sleep-helper/actions/workflows/build.yml/badge.svg)](https://github.com/WildeRNS/TickWatch-sleep-helper/actions/workflows/build.yml)

Трекінг сну на Wear OS (TicWatch Pro 5) з передачею сесій на телефон.

- `applicationId` (обидва застосунки): `io.github.wilderens.sleepsync`
- Ліцензія: MIT
- Мови: англійська (основна), українська

Два застосунки в одному Gradle-проєкті:

- `:wear` — Wear OS-застосунок для **TicWatch Pro 5** (Android 13, API 33). Читає акселерометр і
  пульсометр, рахує стадії сну на годиннику, відправляє готову сесію на телефон.
- `:mobile` — телефонний застосунок (перевірено під Android 15 / LineageOS 22.2). Приймає сесії
  через Wearable Data Layer і показує історію сну.
- `:shared` — спільні моделі й контракт обміну: сесії (`/sleep/session`) і розклад
  (`/sleep/schedule/set`, `/sleep/schedule/request`, `/sleep/schedule/state`).

## Як це працює

1. На годиннику кнопка **«Почати сон»** запускає foreground-сервіс `SleepTrackingService`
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
   `PendingQueue` (SharedPreferences). Далі `SleepSender` шле її через `MessageClient` усім
   підключеним вузлам. Якщо телефона немає — сесія лишається в черзі, кнопка «Повторити відправку»
   дошле пізніше.
5. На телефоні `SleepWearListenerService` (системний `WearableListenerService`) приймає JSON,
   `SleepRepository` зберігає його у `filesDir/sleep_sessions.json`, Compose-екран показує
   тривалість, середній пульс і розподіл стадій.

Сесія коротша за 10 хвилин не зберігається (захист від випадкових натискань).

## Автоматичний режим, зарядка і «Не турбувати»

- Розклад задається з **обох** застосунків: вимикач «Відслідковувати сон за розкладом», час
  початку й кінця (типово 21:00 → 08:00). Вікно може переходити через північ.
- Джерело істини — годинник. Телефон надсилає зміну на годинник і показує стан синхронізації; якщо
  годинник не в мережі, зміна лишається локальною і позначається як несинхронізована. Годинник
  після власних змін сам публікує актуальний стан на телефон.
- На годиннику розклад реалізовано через `AlarmManager.setExactAndAllowWhileIdle` (з фолбеком
  `setAndAllowWhileIdle`, якщо точні будильники заборонені): окремі будильники на старт і на кінець
  вікна. `ScheduleReceiver` також переплановує їх після перезавантаження, зміни часу, зміни
  часового поясу й оновлення застосунку.
- **Зарядка — жорстка заборона.** Старт трекінгу не відбувається, якщо годинник на зарядці; якщо
  зарядку підключили під час сесії — сесія завершується й одразу відправляється на телефон. Після
  зняття з зарядки розклад перевіряється знову.
- **Не турбувати.** Якщо в розкладі увімкнено DND, сервіс на початку сесії ставить
  `INTERRUPTION_FILTER_NONE` і відновлює попередній фільтр після завершення. Потрібен дозвіл
  `ACCESS_NOTIFICATION_POLICY`, і **на Wear OS для нього немає екрана налаштувань** —
  `Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` на годиннику нікуди не резолвиться. Видається
  через adb:

  ```bash
  adb shell cmd notification allow_dnd io.github.wilderens.sleepsync
  ```

  Запис `settings put secure enabled_notification_policy_access_packages <pkg>` **не працює**: список
  виглядає правильно, але `isNotificationPolicyAccessGranted` далі повертає false і застосунок тихо
  не може перемикати DND. Якщо дозволу немає, UI годинника це пояснює замість кнопки, що не працює;
  дозвіл перевіряється при кожному поверненні в застосунок.

## Тулчейн

| Компонент | Версія |
|---|---|
| JDK | Temurin 17.0.21.1 (`~/.local/opt/jdk17`) |
| Android SDK | `~/Android/Sdk`, platform `android-37.2`, build-tools `37.0.0` |
| Gradle | 9.9.3 (wrapper у проєкті) |
| AGP | 9.5.3 |
| Kotlin | 2.5.0 (вбудований Kotlin AGP, окремий `kotlin-android` не потрібен) |
| Compose for Wear OS | 1.7.2 |
| Health Services client | 1.1.0 (на прошивці годинника є `com.google.android.wearable.healthservices`) |

`local.properties` містить `sdk.dir` і в git не потрапляє.

## Клонування і збірка

```bash
git clone git@github.com:WildeRNS/TickWatch-sleep-helper.git
cd TickWatch-sleep-helper
echo "sdk.dir=$HOME/Android/Sdk" > local.properties   # свій шлях до Android SDK
./gradlew assembleDebug testDebugUnitTest
```

Потрібні JDK 17 і Android SDK з `platforms;android-37.2` та `build-tools;37.0.0`.

Артефакти:

- `wear/build/outputs/apk/debug/wear-debug.apk`
- `mobile/build/outputs/apk/debug/mobile-debug.apk`

## Встановлення

Годинник (бездротове налагодження вже спаровано, `adb devices` має показати
`adb-...-xPaWqH._adb-tls-connect._tcp`):

```bash
adb install -r wear/build/outputs/apk/debug/wear-debug.apk
adb shell pm grant io.github.wilderens.sleepsync android.permission.BODY_SENSORS
adb shell pm grant io.github.wilderens.sleepsync android.permission.ACTIVITY_RECOGNITION
adb shell pm grant io.github.wilderens.sleepsync android.permission.POST_NOTIFICATIONS
```

Телефон:

```bash
adb install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```

Обидва застосунки мають applicationId `io.github.wilderens.sleepsync` — це нормальна практика для
пари wear+phone (спільний підпис, сумісність Data Layer), але означає, що вони не встановляться
одночасно на один пристрій.

## Обмеження, про які треба знати

- Якщо процес годинника вбʼють посеред ночі, DND може лишитись увімкненим — попередній фільтр
  зберігається в `SharedPreferences` і відновлюється наступним стартом застосунку.
- Розклад спрацьовує з точністю до хвилини; системи з агресивним енергозбереженням (Mobvoi) можуть
  затримувати будильник на кілька хвилин.
- Стадії сну — **евристика** за рухом і пульсом, не медичний прилад. Точність залежить від посадки
  годинника на руці.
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
| Збір сенсорів | `SensorCollector: Accelerometer registered`, PPG-вікна 60 с кожні 5 хв |
| Сесія 11:11–11:22 | 3453 відліки руху, 169 пульсу, 2 сегменти |
| Сесія 11:29–11:39 | 3312 відліків руху, 143 пульсу, 2 сегменти, середній пульс 61 уд/хв |
| Відправка | `SleepSender: Session … sent to Yura: 38564` |
| Приймання на телефоні (Android 15) | `SleepRepository: Stored session …, 2 total`, файл 13.7 КБ |
| UI телефону | картки за 9 грудня 11:29 і 11:11 з тривалістю, пульсом і смугами стадій |
| `aapt2 dump badging` | `application-label:'TicWatch sleep helper'`, іконка `mipmap-anydpi-v26/ic_launcher.xml` в обох APK |
| Автостарт за будильником | `ScheduleReceiver: Received …ALARM_START` → `Tracking started (auto=true)`, `ActivityManager: Background started FGS: Allowed … reasonCode:ALARM_MANAGER_WHILE_IDLE` |
| Автозупинка | будильник STOP о 13:22:20 (`exactAllowReason=permission`); сесія 13:11–13:22 (180 відліків пульсу) пішла на телефон: `SleepRepository: Stored session ededebb4…, 3 total` |
| DND під час сну | `settings get global zen_mode` = 2 під час сесії, 0 після автозупинки |
| Заборона на зарядці | `plugged=1, status=3` → «Вікно відкрите, але годинник на зарядці», сервіс не стартував; під час сесії `ACTION_POWER_CONNECTED` → сесію завершено, повторного старту немає |
| Синхронізація розкладу | телефон → годинник: `ScheduleListener: Schedule received from the phone` → будильники переплановано; годинник → телефон: `ScheduleSync: Schedule sent to Yura`, UI показує «Синхронізовано з годинником» |

Реальних нічних даних ще немає — сесії по 10 хвилин збирались удень, коли власник рухався, тому в
них домінує AWAKE/LIGHT. Для першої справжньої ночі: запустити «Почати сон» перед сном і
«Зупинити» вранці.

## Відомі дефекти, виправлені під час перевірки

- **Кнопка «Дати доступ до DND» нічого не робила.** `Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS`
  на Wear OS нікуди не резолвиться, `ActivityNotFoundException` ковтався `runCatching`, а стан дозволу
  перечитувався ще до того, як користувач міг його видати. Тепер екран резолвиться перед показом
  (фолбеки: налаштування сповіщень застосунку, сторінка застосунку), стан оновлюється на кожному
  `ON_RESUME`, а якщо екрана немає — UI показує пояснення замість мертвої кнопки.

- `stopSelf()` одразу після запуску відправки скасовував `lifecycleScope` → сесія лишалась у черзі
  (`JobCancellationException`). Тепер завершення йде у власному `CoroutineScope`, сервіс гаситься
  лише після відправки.
- Лічильник черги в UI стартував з нуля в новому процесі → кнопка «Повторити відправку» не
  зʼявлялась. Тепер читається з диска при старті.
- **Зарядка не блокувала старт, якщо статус батареї лишався `DISCHARGING`.** `BatteryManager.isCharging`
  дивиться на `EXTRA_STATUS`, а живлення визначається `EXTRA_PLUGGED`. Після системного перезапуску
  сервіс стартував на зарядці. Тепер «на зарядці» = `EXTRA_PLUGGED != 0` (AC/USB/Wireless/Dock) або
  статус `CHARGING`/`FULL`, плюс раз на хвилину перевірка під час сесії на випадок пропущеної події.

## Локалізація

| Файл | Мова |
|---|---|
| `*/src/main/res/values/strings.xml` | англійська (основна) |
| `*/src/main/res/values-uk/strings.xml` | українська |

Коментарі в коді, логи й основний README — англійською; українська живе лише у `values-uk` і цьому
файлі.

## Ліцензія

MIT — див. [LICENSE](LICENSE). Copyright (c) 2026 WildeRNS.
