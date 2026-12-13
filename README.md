<div align="center">

# MouseTether

**Телефон как мышь и клавиатура для компьютера.**

По Wi-Fi или кабелю. Бесплатно, без рекламы и ограничений, с открытым кодом.

[![Windows 10/11](https://img.shields.io/badge/Windows-10%20%2F%2011-1f1f23?style=flat-square)](#установка)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-1f1f23?style=flat-square)](#установка)
[![Лицензия GPL-3.0](https://img.shields.io/badge/лицензия-GPL--3.0-1f1f23?style=flat-square)](LICENSE)
[![Последняя версия](https://img.shields.io/github/v/release/lredi1337/MouseTether?style=flat-square&color=e53935&label=версия)](https://github.com/lredi1337/MouseTether/releases/latest)

<br>

[![Скачать для Windows](https://img.shields.io/badge/Скачать_для_Windows-MouseTether.exe-e53935?style=for-the-badge)](https://github.com/lredi1337/MouseTether/releases/latest/download/MouseTether.exe)
&nbsp;
[![Скачать для Android](https://img.shields.io/badge/Скачать_для_Android-MouseTether.apk-e53935?style=for-the-badge)](https://github.com/lredi1337/MouseTether/releases/latest/download/MouseTether.apk)

</div>

Сделан по той же схеме, что и [SoundTether](https://github.com/lredi1337/SoundTether): компьютер находится сам, сопряжение по QR-коду.

## Что умеет

- **Тачпад как у ноутбука.** Весь экран — тачпад с ускорением, как в Windows: медленно — точно до пикселя, быстро — через весь экран.
- **Жесты:**

  | Жест | Действие |
  |---|---|
  | 1 палец | курсор; касание — левый клик |
  | удержать и вести | перетаскивание, выделение |
  | 2 пальца | прокрутка с инерцией; касание — правый клик |
  | 3 пальца | касание — средний клик; влево/вправо — переключение окон (Alt+Tab); вверх — все окна; вниз — рабочий стол |

- **Обычная клавиатура телефона.** Gboard, Samsung, SwiftKey — с русским, подсказками, свайп-набором и голосовым вводом. Текст печатается на ПК сразу.
- **Спецклавиши:** Ctrl, Alt, Shift, Win (касание — для одного нажатия, удержание — залипание), Esc, Tab, Del, стрелки, Home/End, PgUp/PgDn, F1–F12. Ctrl+С на русской раскладке работает как Ctrl+C.
- **Медиа:** плей/пауза, треки, громкость ПК. Кнопки громкости телефона тоже управляют громкостью компьютера.
- **Безопасно.** Новый телефон подключается только после «Разрешить» на ПК (или по QR-коду с секретным ключом). Доверенные телефоны можно «забыть».
- **Быстро.** Движение идёт по UDP; если сеть режет UDP, приложение само переходит на TCP.

## Установка

1. **Компьютер:** запустите `MouseTether.exe` (установка и .NET не нужны). Если Windows покажет «Windows защитила ваш компьютер» — у программы нет платной подписи: «Подробнее» → «Выполнить в любом случае». На вопрос программы о брандмауэре ответьте «Да».
2. **Телефон:** установите `MouseTether.apk` (Android 8+). Телефон попросит разрешить установку из этого источника — разрешите.
3. В программе на ПК нажмите **«QR-код для телефона»** и наведите камеру — телефон подключится сразу. Или откройте приложение: компьютер появится в списке, нажмите на него и подтвердите на ПК (код в окне должен совпасть с кодом на телефоне).

**По кабелю:** включите на телефоне «USB-модем» — компьютер появится с меткой USB-МОДЕМ.

## Ограничения

- Всё, что вы набираете, и движения мыши шифруются (AES-256-GCM, ключи новые на каждое подключение); токен телефона по сети не передаётся. При первом подключении без QR-кода сверьте код на телефоне с кодом в окне на ПК: если они разные — нажмите «Запретить».
- Версии с шифрованием (протокол 2) не работают с прежними (1.1 и раньше): обновите и приложение, и программу на ПК.
- На некоторых телефонах (Xiaomi, Samsung, OnePlus) жест тремя пальцами вниз — это системный снимок экрана. Отключите его в настройках телефона, если хотите сворачивать окна этим жестом.
- Windows не даёт программам без прав администратора управлять окнами, запущенными от администратора (Диспетчер задач, окна UAC). Чтобы управлять и ими, запустите MouseTether.exe от администратора.

## Порты

59120 (TCP и UDP) и 59121 (UDP, поиск компьютера). Порт меняется в настройках на ПК и на телефоне.

## Сборка

```powershell
# ПК (.NET 8)
cd pc
dotnet build MouseTether.sln -c Release
dotnet run --project MouseTether.SelfTest        # самопроверка: протокол, сопряжение, точность курсора
dotnet publish MouseTether.Server -c Release -o ..\dist --self-contained true -p:EnableCompressionInSingleFile=true

# Android (JDK 17+, Android SDK)
cd android
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat assembleRelease
```

Ключ подписи APK берётся из `MOUSETETHER_SIGNING` или `%USERPROFILE%\.mousetether-signing\keystore.properties`; без него — отладочный ключ.

```
pc/        программа для Windows (WPF) и самопроверка
android/   приложение для Android (Kotlin, Jetpack Compose)
protocol/  описание протокола
tools/     генерация иконки
```

## Лицензия

[GPL-3.0](LICENSE). Используются QRCoder (MIT), AndroidX и Jetpack Compose (Apache-2.0).
