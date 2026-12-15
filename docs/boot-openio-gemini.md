# Отдельный автозапуск OpenIO и Gemini ADB Helper

По запросу пользователя 2026-12-12 установлен отдельный ELF-запускатель
`/odm/openio-gemini/boot-launcher` и обновлён только его init-файл
`/odm/etc/init/quasar-openio.rc`. Команда сервиса — `quasar_openio_boot`.
Исходник: `app/src/main/cpp/quasar_launcher.c`.

Init исполняет ELF напрямую после `sys.boot_completed=1`. Запускатель ожидает
уже настроенную StationBreak среду, сам не меняет SELinux, запускает OpenIO
через `/system/bin/cmd activity start-foreground-service`, затем Gemini Helper
через `/system/bin/app_process`. Shell-скрипты в загрузочном пути отсутствуют.

Перед запуском помощника root-процесс читает существующий 32-байтовый ключ из
`/data/user/0/ru.geministation/files/adb-helper.key`, проверяя размер, тип файла
и владельца. Дочерний процесс получает ключ через stdin/pipe и сбрасывает UID,
GID и группы до обычного ADB shell. Ключ не записывается и не выводится.
Установленный APK помощника определяется заново через `cmd package path`;
его собственные проверки подписи, целостности и ключа сохраняются.

Родитель остаётся работающим, чтобы init не убил дочерний процесс, и повторно
запускает помощника после его завершения. Блокировки предотвращают дубли.
При отсутствии APK/ключа запуск OpenIO от этого не зависит.
Проверка предусловий без запуска: `boot-launcher --check` от root.
Журнал: `/data/local/tmp/openio-gemini-boot.log`, режим 0600.

Прежний путь `/odm/quasar-openio/quasar-openio-launcher` содержит такой же ELF:
текущий init до следующей ручной загрузки использует уже прочитанный старый путь.
Старые файлы сохранены в `/data/local/tmp/openio-gemini-boot-backup`.
Новая версия приложения использует `/odm/openio-gemini/boot-launcher`.

Проверено без перезагрузки: выполнение ELF, `--check`, запуск существующего
init-сервиса, помощник с UID 2000 и ответ Gemini «ADB Helper подключён и подтвердил
права shell». `/odm` возвращён в ro, AVB сохранил `green/enforcing/locked`,
vbmeta digest `6cb39bd738e9cc0ce48bf2ae56903f6f9c618c25998e0fb45ce9f505bcc601c1`.
Аудиослужбы сохранили PID 3140/3689. Микрофонные испытания не возобновлялись.
Полная загрузка с новым init-файлом ещё не проверена: Станция не перезагружалась.
SHA256 установленного ELF и упакованного asset:
`c79587ff2505289296e9c2455972a8244e3b1779c559504b69dcc82515b2375b`.
