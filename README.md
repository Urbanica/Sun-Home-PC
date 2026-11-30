# Sun Home PC

Десктопное приложение для Windows (Edge WebView2, дизайн **Material Design 3 Expressive**) для управления двойными Bluetooth (BLE) лампами **Sun Home / iStar / QH-Tek (`com.qh.mlight`)**.

## Возможности
* **Две независимые зоны (`Star5`):**
  * **Передняя подсветка (Стол):** режимы *Смешанный / Тёплый (WW) / Холодный (CW)*, яркость `3–100%`, быстрые пресеты.
  * **Задняя RGB-подсветка:** цветовой круг HSV, пипетка с экрана, 8 пресетов, яркость `3–100%`.
* **Плавность переходов (`0–100%`):** настраиваемая интерполяция цвета, температуры и яркости (~28 FPS) во всех режимах.
* **Ambilight:** захват цвета с выбранного монитора (поддержка нескольких мониторов через `mss`).
* **Эффекты:** 32 встроенных динамических режима с регулировкой скорости и яркости.
* **Светомузыка:** захват системного звука ПК (WASAPI Loopback) или микрофона, режимы *Диско / Пульсация / Спектр*.
* **Таймеры и удобство:** обратный отсчёт, ежедневное расписание, системный трей, автосохранение настроек в `settings.json`, защита от повторного запуска.

## Запуск из исходников
```powershell
python -m venv .venv
.\.venv\Scripts\pip install -r requirements.txt
.\.venv\Scripts\pythonw app.py
```

## Сборка `.exe`
```powershell
.\.venv\Scripts\pip install pyinstaller
.\.venv\Scripts\pyinstaller --noconfirm --onefile --windowed --name SunHomePC --icon assets\app_icon.ico --add-data "ui;ui" --add-data "assets;assets" --exclude-module PySide6 --exclude-module PySide6_Essentials --exclude-module PySide6_Addons --exclude-module PySide6_WebEngine --exclude-module PySide6_Pdf --exclude-module shiboken6 --exclude-module tkinter app.py
```
