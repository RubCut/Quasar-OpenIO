# Кнопка Алисы на корпусе

В веб-панели откройте **Настройки → Кнопка Алисы**. При установке или удалении
приложения нажмите «Обновить список». Для приложения OpenIO предпочитает
телевизионную точку входа (Leanback). Для Activity выбирайте пакет и класс из
списка доступных внешним приложениям компонентов. Для Intent доступны запуск
Activity, отправка Broadcast и запуск обычной службы или службы с уведомлением.

В поле Action или URI можно указать Android action, ссылку или полный Intent
URI с параметрами. Для ссылок используется `android.intent.action.VIEW`.
Если выбран пакет, он должен совпадать с указанным в URI. Для службы укажите
пакет или компонент. На Android 9 фоновый запуск обычной службы может быть
запрещён. Вариант `foreground_service` подходит только службам, которые сами
вызывают `startForeground()` и показывают уведомление. Доступ проверяется Android с правами приложения OpenIO.
Для Broadcast успешная отправка не гарантирует наличие активного получателя.

`GET /api/alice/button` возвращает сохранённый `target`. Добавьте `?choices=1`,
чтобы получить также `apps` с полями `label`, `package`, `launchable` и
`activities`. Список зависит от установленных на Станции приложений.

`POST /api/alice/button` принимает JSON одного действия. Для однократной
проверки отправьте тот же JSON на `POST /api/alice/button/test`.

| Действие | JSON |
| --- | --- |
| Запустить приложение | `{"type":"app","package":"ru.geministation"}` |
| Открыть Activity | `{"type":"activity","package":"ru.geministation","activity":".MainActivity"}` |
| Вызвать Gemini | `{"type":"intent","delivery":"activity","package":"ru.geministation","intent":"android.intent.action.ASSIST"}` |
| Отправить Broadcast | `{"type":"intent","delivery":"broadcast","package":"org.example","intent":"intent:#Intent;action=org.example.SHOW;S.page=clock;end"}` |
| Запустить службу | `{"type":"intent","delivery":"service","intent":"intent:#Intent;component=org.example/.ExampleService;end"}` |
| Убрать назначение | `{"type":"none"}` |

Проверяйте поле `ok` в ответе. Ошибка в `error` объясняет, почему команда не
выполнена. При сохранении действие заменяет только привязку `ALICE` в
`/api/remap`. Сброс всех привязок также удаляет это назначение. Событие
`alice_launch` сообщает результат отправки с источником `button` или `test`.
