# Дурак Wi-Fi (Android APK)

Полноценное автономное Android-приложение карточной игры «Дурак» 1 на 1 в одной сети Wi-Fi или через мобильную точку доступа (без интернета и без ПК).

[![Скачать APK](https://img.shields.io/badge/Download-APK%20v0.0.1--beta-2ea44f?style=for-the-badge&logo=android&logoColor=white)](https://github.com/MaR1k1337/durak-wifi/releases/download/v0.0.1-beta/DurakWiFi-v0.0.1-beta.apk)
[![Все релизы](https://img.shields.io/github/v/release/MaR1k1337/durak-wifi?include_prereleases&style=for-the-badge&label=Release&color=0969da)](https://github.com/MaR1k1337/durak-wifi/releases)

> Если репозиторий приватный, скачивание по прямой ссылке работает после входа в GitHub. В публичном репозитории кнопка скачивает APK сразу без авторизации.

## Как получить готовый `.apk` за 2 минуты (без Android Studio)

1. Распакуйте этот архив.
2. Создайте пустой репозиторий на GitHub (например, `durak-wifi`).
3. Залейте **содержимое папки** `DurakWiFi_Android` в корень репозитория (включая скрытую папку `.github/workflows/build-apk.yml`).
4. Откройте вкладку **Actions** в репозитории — сборка **Build Durak Wi-Fi APK** запустится автоматически (идёт ~2–3 минуты).
5. Нажмите на завершённый запуск → блок **Artifacts** → скачайте **`durak-wifi-apk`** → внутри готовый **`app-debug.apk`**.
6. Установите `app-debug.apk` на оба Android-телефона (разрешив установку из неизвестных источников).

## Как собрать локально через Android Studio

1. Откройте папку `DurakWiFi_Android` в Android Studio (File → Open).
2. Дождитесь синхронизации Gradle.
3. Меню **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Готовый файл появится в `app/build/outputs/apk/debug/app-debug.apk`.

## Как играть

1. Подключите оба телефона к одной Wi-Fi сети (или включите **точку доступа** на первом телефоне и подключите к ней второй).
2. На **первом телефоне**: нажмите **«Запустить сервер и создать»** → выберите режим (**Подкидной / Переводной**, **36 / 24**) → **«Создать комнату»**.
3. На **втором телефоне**: нажмите **«Найти игру в сети Wi-Fi»** → **«Войти»** (либо введите IP-адрес первого телефона вручную; если APK стоит только на одном телефоне, второй может просто открыть `http://<IP>:8080` в браузере).
