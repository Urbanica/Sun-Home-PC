# Sun Home (PC + Android)

Контроллер для двойных Bluetooth (BLE) ламп **Sun Home / iStar / QH-Tek (`com.qh.mlight`)** в стиле **Material Design 3 Expressive** — десктопное приложение для Windows (`SunHomePC.exe`) и нативное приложение для Android (`SunHome.apk`).

## Скачать на Android (QR-код)
Наведи камеру телефона на QR-код, чтобы скачать последнюю версию **`SunHome.apk`** напрямую с GitHub Releases:

<img src="assets/github_apk_qr.png" alt="QR-код для скачивания SunHome.apk с GitHub" width="220" />

- Прямая ссылка на APK: **[SunHome.apk (Latest Release)](https://github.com/Urbanica/Sun-Home-PC/releases/latest/download/SunHome.apk)**
- Все релизы (Windows + Android): **[GitHub Releases](https://github.com/Urbanica/Sun-Home-PC/releases)**

## Возможности
* **Две независимые зоны (`Star5`):**
  * **Передняя подсветка (Стол):** режимы *Смешанный / Тёплый (WW) / Холодный (CW)*, яркость `3–100%`, быстрые пресеты.
  * **Задняя RGB-подсветка:** цветовой круг HSV, пипетка с экрана (ПК), 8 пресетов, яркость `3–100%`.
* **Плавность переходов (`0–100%`):** настраиваемая интерполяция цвета, температуры и яркости (~28 FPS) во всех режимах.
* **Android-приложение (`android/` -> `SunHome.apk`):**
  * **Режим «Авто»:** автоматически подключается к `Sun Home PC` по Wi-Fi (UDP-поиск на порту `47866`), а если ПК выключен — переходит на прямое управление лампой по Bluetooth BLE.
  * **Режим «Wi-Fi ПК»:** одновременное двустороннее управление с компьютера и телефона (включая Ambilight и системную светомузыку ПК).
  * **Режим «Bluetooth»:** автономное управление с телефона без ПК + светомузыка от микрофона и локальные таймеры.
* **Ambilight (ПК):** захват цвета с выбранного монитора (поддержка нескольких мониторов через `mss`).
* **Эффекты:** 32 встроенных динамических режима с регулировкой скорости и яркости.
* **Светомузыка:** системный звук ПК (WASAPI Loopback) или микрофон, режимы *Диско / Пульсация / Спектр*.
* **Таймеры и удобство:** обратный отсчёт, ежедневное расписание, автозапуск Windows в трей, раздача `SunHome.apk` по QR-коду в локальной сети.

## Запуск ПК из исходников
```powershell
python -m venv .venv
.\.venv\Scripts\pip install -r requirements.txt
.\.venv\Scripts\pythonw app.py
```

## Сборка `.exe` и `.apk`
```powershell
.\.venv\Scripts\pyinstaller SunHomePC.spec --noconfirm
```
```powershell
cd android
.\gradlew.bat :app:assembleDebug --no-daemon
```
