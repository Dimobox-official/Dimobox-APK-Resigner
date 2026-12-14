<img src="icon.png" width="96" align="right" alt="">

# Dimobox APK Resigner

Android-приложение от **Dimobox**: помогает поставить старые APK на новый Android. Оно переподписывает APK своим ключом и, если нужно, правит манифест и раскладку нативных библиотек, а потом устанавливает его через системный установщик.

**[⬇ Скачать последнюю версию](../../releases)** (файл `Dimobox-APK-Resigner-<версия>.apk`)

> 🧪 Сейчас это **бета-версия**: возможны ошибки. Пишите о них в [Telegram](https://t.me/dimobox_official).
>
> Исходный код опубликован 14 декабря 2026 года. Готовые сборки находятся во вкладке Releases.

## Возможности

- переподпись APK своим ключом (схемы v1 + v2 + v3). Помогает, когда APK не ставится из-за старой или битой подписи;
- манифест: поднимает `targetSdkVersion` до минимума, который требует новый Android, и снимает `maxSdkVersion`;
- снятие text relocations в старых 32-битных `.so`, без которых такие библиотеки не грузятся с новым targetSdk;
- копирование `lib/armeabi` в `lib/armeabi-v7a`, если телефон знает только v7a;
- проверка архитектуры: если библиотек под телефон нет и сделать их нельзя, программа сразу говорит об этом и не пытается ставить APK;
- один ключ на все приложения, поэтому переподписанные APK обновляются друг поверх друга;
- подробный лог каждого шага;
- Android 8.0 и новее.

### ⚠ Экспериментально: телефоны только с 64-бит

На телефонах без поддержки 32-бит (например, часть устройств на Android 16) программа копирует 32-битные библиотеки в `lib/arm64-v8a`, чтобы APK установился. Сам код при этом остаётся 32-битным. Приложение, которое загружает эти библиотеки, **вылетит при запуске** с ошибкой `is 32-bit instead of 64-bit`. Работать будут только приложения, которые обходятся без своих библиотек.

## Чего программа не делает

- не отключает Google Play Protect и не скрывает приложения от него;
- не превращает 32-битный код в 64-битный;
- не обходит лицензии и защиту приложений.

## Установка

Скачайте APK из [Releases](../../releases), откройте его на телефоне и разрешите установку из этого источника, если Android спросит. При первой переподписи программа попросит разрешение на установку приложений, его нужно выдать.

---

## English

Android app by **Dimobox** that helps install old APKs on new Android: it re-signs the APK with its own key (v1 + v2 + v3), raises `targetSdkVersion`, removes `maxSdkVersion`, fixes text relocations in old 32-bit `.so` files, copies `armeabi` libraries to `armeabi-v7a` when needed, and installs the result through the system installer. **Beta.** On 64-bit-only phones it experimentally copies 32-bit libraries to `arm64-v8a` so the APK installs, but apps that load them will crash on launch. Source code published on December 14, 2026. Prebuilt packages are available under Releases. Download from [Releases](../../releases). Android 8.0+.

---

Автор / author: **Dimobox** · [Telegram](https://t.me/dimobox_official) · [YouTube](https://youtube.com/@dimabox_tests) · [Boosty](https://boosty.to/dimobox)

## Сборка из исходников / Build from source

Нужны JDK 17 и Android SDK 34. Укажите путь к SDK через ANDROID_HOME или локальный local.properties, затем запустите:

    .\gradlew.bat :app:assembleDebug :app:testDebugUnitTest

APK появится в app/build/outputs/apk/debug/. [Авторство / Attribution](CONTRIBUTING.md).
