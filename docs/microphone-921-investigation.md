# Микрофон build 921: результаты исследования

Эти результаты дополняют [проверки 0.4.0](validation-0.4.0.md).
На 2026-12-14 при **SDK Stop** три независимые записи Gemini после исправления
lease дали ненулевой PCM, в том числе после пауз длиннее пяти секунд. После
исправления лимита в HAL проверены 70 последовательных открытий микрофона.
После **SDK Start** штатный процесс оставил физический вход в standby,
и mono-клиент получал нули. Подробности приведены в разделе «Отдельные записи
Gemini и запуск SDK». История проверок и разбор отказов приведены ниже.

## Обычный Android-клиент

Отдельный APK `dev.openio.micprobe` установлен как обычное приложение, UID 10057,
с единственным разрешением `RECORD_AUDIO`. Пробы сохраняют JSON-метрики;
звуковые файлы не создаются. Native-вызовы ограничены watchdog 3 секунды.

| Запрос | Наблюдение |
| --- | --- |
| MIC, mono, 16 кГц, без preference | AudioRecord создан, start отклонён с native status −38 |
| MIC, mono, 48 кГц, без preference | Такой же отказ start, 0 кадров |
| MIC, mono, 16 кГц, preferred Built-In Mic id 5 | Один запуск вернул 32 000 samples, RMS 100.64; повторный завис в start и завершён watchdog только своего APK |
| UNPROCESSED, index16, 48 кГц, без preference | 96 000 кадров нулей, фактический BLE route; HAL сообщал EBUSY физического PCM |

Предпочтение id 5 не подтверждает физический источник первого ненулевого
результата. Actual vendor `getInputForAttr` при явно выбранном Built-In Mic
или BLE и PCM16/mono/16 кГц выбирает remote-модуль через `RemoteLibTable`.
Свойство `persist.vendor.tv.last_remote_vidpid=057a006f` соответствует
`Omni Remote`; одновременно наблюдались вызовы RcuVoiceServer.
Эту пробу нельзя считать доказательством передачи микрофона Станции.

После зависшего APK PID io и аудиослужб сохранились, однако io пересоздал свой
AudioRecord. Поэтому неизменный PID сам по себе не доказывает отсутствие
вмешательства в захват. Второй физический reader далее не используется.

## Почему одной смены формата недостаточно

Actual ARM32 `libaudiopolicymanagerdefault.so`, BuildID
`6518b034d9394aedbdba42bf77b1ce27`, уже допускает concurrency для source MIC.
Обычный `getInputForDevice` создаёт новый descriptor; поиска существующего
входа io в этой ветке нет. Built-in profile имеет `maxActiveCount=1`,
`curActiveCount=1`; start нового descriptor возвращает −38.

Повтор session io не создаёт независимого клиента и способен столкнуть
маршруты с разными UID. MMAP и SoundTrigger не дают штатного подключения
обычного MIC-клиента к существующему io. Увеличение active limit само по себе
разрешило бы дополнительный I/O, но не копию уже захваченного PCM.

ALSA `/proc/asound/card0/pcm1c/info` показывает один занятый capture substream.
Actual `libtinyalsav2.so` открывает PCM с `O_RDWR|O_NONBLOCK`, без `O_APPEND`.
В primary HAL второй stream дополнительно перезаписывает единственное поле
`active_input`, а его ошибка или standby очищает поле без восстановления
прежнего владельца. Второй `pcm_open` не является способом раздачи звука.

## Чтение копии из памяти io

Root-диагностика прочитала AudioRecord ring текущего io через O_RDONLY
`/proc/<pid>/mem`, не изменяя cursor, control block или память процессов.
За 2004.1 мс получены 96 000 кадров PCM16/index16/48 кГц, потерь не было.
PCM не сохранялся и не передавался по сети; выводились только метрики.

У найденного active ring счётчики обновляются; прежняя arena не меняется.
Для actual ARM64 `libaudioclient.so` проверены размер control block 0xe0,
offsets frameCount 0xa8, flags 0xac, front 0xb0, rear 0xb4. Эти offsets,
адрес arena и PID нельзя переносить на другое устройство без проверки
бинарника и runtime identity. Адреса и PID не являются контрактом backend.

Ненулевые каналы в этой пробе: 0–12; 13–15 были нулевыми. Назначение канала
нужно подтвердить по capture pipeline; усреднение 16 каналов недопустимо.
Для mono16k нужен выбор доказанного канала и фильтрованный resampling
mono48k → mono16k с непрерывным состоянием.

Автоматический ARM64/API28 helper впоследствии проверен на устройстве в режиме
inspection-only: сверил actual `libaudioclient.so`, сам выбрал обновляющийся
ring и штатно завершился по TERM после четырёх секунд. В этом режиме он
вообще не выдаёт PCM. PID io, HAL и audioserver сохранились. Это проверка
обнаружения структуры, а не физического сигнала, карты каналов или mute.

**Ограничение свежести:** primary `in_read` иногда возвращает запрошенный
byte count после ошибки PCM и не обнуляет весь caller buffer. Следовательно,
движение shared-ring rear не доказывает успешный аппаратный read. Состояние
ALSA RUNNING и продвижение hw/appl pointers полезны как дополнительные
проверки, но пока не доказывают свежесть каждого выдаваемого блока.

## Аппаратное mute и доставка

Input event0 — `gpio_keypad`, switch `SW_MUTE_DEVICE` (EV_SW/14). Диагностический
tap проверяет switch до и после копирования и обнуляет блок при mute или
ошибке чтения состояния. Полная проверка ручного аппаратного mute/unmute
при работающем обычном приложении ещё не проведена.

Нужны gate непосредственно перед выдачей, очистка очереди и resampler при
mute/смене источника, защита от старых in-flight блоков, отдельные UID/session
клиентов и сохранение стандартных permission/AppOps-проверок Android.

Готовый путь доставки обычному default MIC пока не подтверждён. Повторное
использование descriptor требует исключить forced routing при start второго
клиента и удержание physical capture после остановки io. Отдельный virtual
HAL требует доказать выбор mono profile и изоляцию его audio patches от io.
Ни один из этих кандидатов в установленном APK не включён.

## Ограниченный слот primary/effect proxy

Отдельный кандидат primary копирует raw mic0 только после успешного исходного
stock `pcm_read`. Второй PCM не открывается. Приложению предназначен отдельный
mono input с локальными audio patches; исходный index16 stream делегируется
оригинальному HAL. Effect proxy отделяет этот mono I/O от штатного VQE,
небезопасного для mono buffers. Primary возвращает виртуальный stream только
после проверки exact effect identity и положительного admission для этого I/O.

Source lease по умолчанию отсутствует. Root-запись связана с boot/PID/starttime,
монотонным временем, возрастающей generation и TTL не более пяти секунд.
Аппаратный mute, software mute, ошибка или истечение lease закрывают выдачу
и очищают очередь. Эти условия проверены на хосте; физическое mute/unmute
с обычным приложением ещё требует проверки на Станции.

На build921 выполнен обратимый слот трёх per-file RAM binds. Primary
`a0ff5f51…` и effect `ea995d15…` загрузились в настоящий HAL; их оригиналы
загрузились из sealed memfds в существующей namespace. Сохранённые mappings
сверены с backing inode и program headers каждого ELF: по одной canonical
загрузке. Stock input54/session17/UID10039, enabled VQE и единственный physical
reader продолжили работу16ch/48k, period3072/buffer12288. Обычный mono-клиент
и source lease в этом слоте не запускались.

Watchdog самостоятельно восстановил оригиналы. После восстановления совпали
исходные firmware/root identity, canonical hashes, mounts, OTA-правила и
настройки OpenIO; сохранён существующий audioserver bind. Этот результат
доказывает загрузку пары и восстановление штатного capture, но ещё не передачу
физического микрофона приложениям. Материалы: `/tmp/opencode/quasar-mic-install/`,
`PARENT-REVIEW.md`, `mic-slot02-runtime-corrected.json`, `after-mic-slot02.json`.

Следующий слот с primary `349c90dc…` и effect `d484f857…` подтвердил отдельный
active mono input62/session9 для обычного UID10057: default MIC/mono48,
builtin route5/type15, отдельный audio patch. Исправление точного адреса
`bottom` позволило создать этот маршрут. При первом чтении упал HAL
(SIGSEGV в reader, fault0x3c0); приложение не получило кадров и завершило
свой процесс по timeout. Нулевая выдача при закрытой lease этим не доказана.
Source lease не выдавалась. Контроллер восстановил originals; повторно
подтверждены stock capture16/48 и исходные root/OTA/mount/settings invariants.
Tombstone и результаты сохранены в `mic-slot03-*` локального каталога trial.

Offline review actual HIDL4 подтвердил причину crash: в legacy
`audio_stream` после `dump` пропущены `get_device` и `set_device`, поэтому
candidate ставил `read` на `0x34` вместо фактического `0x3c`. Для actual
HIDL4 вызов `read` попадал в `position`, что совпадает с PC imageVA`0x48b0`
и fault`0x3c0`. Actual binary сохранён локально с SHA256
`936d3344e5bfad9874565bc383d765417b75e7c56026b9094eef61b5c9951561`.

Изолированный candidate v1 добавляет только эти два callback и сохраняет
остальные production guards без изменений. Его primary identity:
`e3f531887c914282c46a37278732ad1733e6bd263fc41aa5aefd3d166681fa80`, BuildID
`cf5c3dd1cac1e3b4a10a9c2a31bef665d42f3696`; host ASan/UBSan, ARM32 layout
regression и link прошли. Effect review-v6 точно закреплён за этой primary:
effect SHA256 `80cdb6a719217fa73bdfa293467fc3e9bf4052485f15664aeacb3235eb08f478`,
BuildID `02bb4fc6a8b4812bba966b5e5420e9e44bd6b07c`; `effect.identity` SHA256
`161498a85d042783d098b28f9e7c56c485787bfd887da51f0afc85ba732dc8c3`.
Локальный loader-only review-r5 прошёл host/namespace/ELF identity проверки,
его ARM32 helper SHA256 `3ab8d64cda93bc9b4463acdaf2fa6d97a74fa974a13f1b3e8b3a435a1f01f6ed`.
Это состояние локальной подготовки до slot04/slot05; результаты последующих
запусков приведены ниже. Физический сигнал этой парой не доказан.

Actual AudioFlinger допускает index16 и отдельные normal RecordTrack с
собственными converters. Однако повторное использование RecordThread io
не изолирует effects: добавление второй цепочки при существующей возвращает
−38, а оставшийся клиент способен удерживать capture после остановки io.
Этот вариант доставки далее не выбран.

Actual `/vendor/etc/audio_effects.xml` автоматически назначает source MIC
эффект `YandexVQE`. Отдельный mono RecordThread изолирует цепочку от io, но
совместимость VQE с mono и независимость его backend требуют проверки.
Установка proxy HAL без проверки этого условия не выполняется.

Штатный audiosender экспортирует mono16k через WebSocket, но новое соединение
вытесняет прежнего клиента, а streaming временно отключает сбор истории.
Поэтому этот интерфейс не выбран как пассивный источник production backend.

## Сохранённые доказательства

Локальные диагностические материалы рабочего компьютера:

- `/tmp/opencode/quasar-mic-priority/` — обычный APK, policy/proc snapshots,
  actual ELF, readonly tap и JSON-результат.
- `/tmp/opencode/quasar-mic-native/PHYSICAL-HAL.md` — actual HAL read,
  ownership, ошибки, mono и mute.
- `/tmp/opencode/quasar-mic-native/POLICY-SHARING.md` — actual policy,
  session/UID lifecycle и tinyalsa open.
- `/tmp/opencode/quasar-mic-io/REPORT.md` — штатный audiosender и его влияние
  на общего клиента и history collector.
- `/tmp/opencode/quasar-mic-shared/` — автоматический inspection-only helper,
  IPC-контракт, host-проверки и результат ограниченного запуска на устройстве.
- `/tmp/opencode/quasar-mic-native/ACTUAL-AF-RISKS.md` — проверка actual
  AudioFlinger, fanout, effect chains и lifecycle.
- `/tmp/opencode/quasar-mic-app/CHANNEL-MAP.md` — трасса порядка Java/JNI/io;
  точная карта текущего выхода VQE пока не установлена.

В этом этапе не было reboot, обновления firmware, изменений root, ADB,
OTA-блокировок, роутера, SELinux или повторения dynamic recorder mix.

## Bounded slot после HIDL4 ABI-fix

После нового read-only baseline был подготовлен matching bundle: primary
`e3f531887c914282c46a37278732ad1733e6bd263fc41aa5aefd3d166681fa80` и effect
`80cdb6a719217fa73bdfa293467fc3e9bf4052485f15664aeacb3235eb08f478`.
Deploy/check stage прошли. В slot04 HAL PID не изменился и штатный физический
capture продолжал RUNNING 16ch/48k с тем же владельцем. Но первоначальное
описание «AudioRecord завис на open» было преждевременным: probe завершился с
`stage=open`, null session/route, нулём samples/read calls и
`stop_reason=cancel_cleanup_timeout`. В исходнике probe open имеет отдельный
3-секундный stage deadline; `cancel_cleanup_timeout` означает, что до его
истечения пришёл вызов отмены, после которого 500-мс watchdog убил процесс.
Причина отмены не записана; lifecycle pause возможен, но конкретное событие не
установлено. Системные логи показывают завершение процесса приложения примерно
через секунду после старта, а policy dump during/after содержит только штатный
input54/UID10039. Значит, успешное создание AudioRecord не наблюдалось, но этот
результат не доказывает ни таймаут native open, ни отказ HAL.

Lease не выдавалась. Автоматический rollback завершился успешно,
stock hashes/mounts повторно подтверждены, stage архивирован. Slot04 также не
доказывает физический сигнал или closed-gate silence; backend остаётся
непроверенным и не готов к production. Подробности и сохранённые root-visible
логи: `/tmp/opencode/quasar-mic-install/SLOT04-OPEN-CANCEL-REVIEW.md`.

### Проверка AVB и системных разделов

Во время ограниченного trial три активных файла в `/vendor` временно
перекрывались read-only bind-mount'ами из `/data/vendor` staging; это не была
запись в underlying раздел или блочное устройство. `/system` в этом слоте
только читался/хешировался; существующий до слота bind
`/system/bin/audioserver` не менялся. Не выполнялись flash/fastboot, writable
remount, изменения boot/vbmeta/AVB или reboot.

После rollback read-only проверка подтвердила отсутствие proxy bind/lease,
read-only root и `/vendor` в shell/init namespace, firmware `5000000921` и
совпадение закреплённых system/vendor hashes. Boot properties показывают AVB
`green`, verity `enforcing`, vbmeta `locked`. Это не поблочная проверка всех
разделов; полный read-only аудит сохранён в
`/tmp/opencode/quasar-mic-install/avb-safety-readonly-20261212-083043.json`.

Offline `SLOT03-READ-REVIEW.md` дополнительно фиксирует пределы доказательства:
старая таблица действительно несовместима с фактическими HIDL4 offset-ами, а
исправленная таблица проходит 14 ASan/UBSan групп, ARM32 проверки и child
reproduction старого misdispatch. Однако exact vendor source для двух
промежуточных callbacks локально отсутствует, поэтому это structural ABI-fix,
а не доказательство PCM, closed-gate silence или готовности production backend.
Старые `349c90…` primary и review-v5 effect сохранены неизменными; новая пара
review-v6 остаётся отдельным кандидатом. Slot04 не подтвердил поведение
исправленного input open, поскольку probe был отменён до успешного создания
AudioRecord; точная причина отмены в сохранённом JSON отсутствует.

## Slot05: диагностика запуска и полный input ABI

Probe 1.2 сохраняет первую причину отмены, monotonic lifecycle/stage trace,
возвраты build/start, resumed/focus и отдельный режим без AudioRecord. Прежние
границы watchdog сохранены. Host-проверки и API28 reference check прошли;
подпись и UID10057 не изменились. SHA256 установленного APK:
`2280bbd88b78068e529f5b69fc567e2d313f193061c4989397f324d58e8ddc15`.
Lifecycle-only контроль оставался resumed/focused более четырёх секунд и
не создавал recorder. Это не устанавливает причину отмены в slot04.

Slot05 с той же парой `e3f531…/80cdb6…` создал обычный MIC/mono48 AudioRecord,
session17. Build вернулся за 1157 мс, start — за 373 мс, но состояние RECORDING
не наступило. Probe сохранил `start_error`, `cancelled=false`, отсутствие
первой причины отмены и resumed/focused Activity. Read не вызывался; samples
отсутствуют. Одновременно HAL18672 упал в HIDL4 `StreamIn::updateSinkMetadata`.
Это ошибка HAL ABI до чтения, а не lifecycle-отмена и не доказанная тишина.

Полный tombstone имеет SHA256
`667e7942f04c2270c5cf60345013c038648f97c5d5fb9aa4ae29b5069b54902d`.
Actual HIDL4 загружает metadata callback из `audio_stream_in + 0x5c`
(`0x20a28`, затем вызов `0x20ad6…0x20ada`). В неполном synthetic объекте
там находился patch handle `0x60000001`; tombstone содержит именно это значение
в r2 и переход на PC `0x60000000`. Исправленная ранее позиция read не устранила
отсутствующий хвост таблицы. Эту пару повторно не использовать.

Source lease не выдавалась. Обязательный rollback завершился code0; исходные
hashes, stock capture16/48, root/ADB, OTA и настройки OpenIO подтверждены.
AVB остался green/enforcing/locked. Stage архивирован в
`/data/vendor/openio-mic-restored-slot05-diagnostics12`. Процессы io.sdk и
OpenIO сохранились; HAL/audioserver восстановлены. Материалы находятся в
`/tmp/opencode/quasar-mic-install/slot05-*` и `after-slot05-diagnostics12.json`.

### Отдельный кандидат с полной таблицей

`review-patch-hidl4-v2` добавляет все оставшиеся input callbacks Android 9:
start/stop (`0x48/0x4c`), mmap buffer/position (`0x50/0x54`), active microphones
(`0x58`) и sink metadata (`0x5c`). Размер input table — `0x60`; private state
расположено после неё. Неиспользуемые MMAP callbacks равны NULL; MMAP-проб
не проводилось. Metadata notification ничего не меняет в маршруте или gate.

Все stream/input offsets и размеры сверены компилятором ARM32 с полными
декларациями AOSP `android-9.0.0_r61/include/hardware/audio.h`. Закреплённые
instruction bytes actual HIDL4 подтверждают read/lost/position и metadata.
Регрессия отвергает обе старые неполные таблицы. Host ASan/UBSan вызывает
metadata через независимый ordinal23 после создания patch и проверяет
сохранность gate/штатного capture. Все 14 групп primary checks прошли.

Primary SHA256:
`115c11764287e20a21e0dd489053524b85037bd105661ea12ba75e45ef19fe49`,
BuildID `4128e9fe3cc5308d108694e01ca71448b8bc1876`.
Matching effect review-v7 SHA256:
`34c01644215e3137df021adfda97309f3379b40536247e0da6389215e81b6215`,
BuildID `323795ed5c97273b2eb80c077ca2fb68571aaf9e`.
Sidecar `effect.identity` SHA256:
`de7ef7560db143273710059beb95910b0aa6426c587f399910d7b9e7b283294d`.
Loader review-r6 закрепляет именно эту пару; SHA256 helper:
`381cc67d36bc434f65f314d288d5192dd91f91f4f7cf7cec0503da1ab2871272`.
Его host identity/namespace/ELF checks и проверка сохранности прежних revisions
прошли. Это локальные доказательства; live read, closed-gate samples,
физический сигнал и аппаратное mute/unmute новым кандидатом ещё не проверены.
Общий Android-вход в продукте по-прежнему выключен.

### Slot06: полный ABI, обычный MIC и closed-gate silence

С новым matching bundle выполнен bounded default-closed trial. Полная input
таблица предотвратила прежнее падение: обычный AudioRecord под UID10057,
разрешение `RECORD_AUDIO`, MIC/mono48 и PCM16 перешёл в RECORDING, получил
route id5/type15 (`Built-In Mic`) и завершился штатно. За 3 с вернул
144000 samples; `nonzero=0`, RMS и peak равны нулю. Source lease всё время
отсутствовала. Это первый live result, доказывающий нормальный Android MIC
input и тишину закрытого gate, но не наличие физического сигнала.

Во время чтения в AudioPolicy одновременно видны отдельные input54/UID10039
и input62/UID10057; единственный физический ALSA capture оставался RUNNING
16ch/48k с тем же owner PID до, во время и после probe. На старте и после
rollback primary/effect/policy, stock memfd mappings и capture проверены;
автоматический rollback завершился code0, stage архивирован в
`/data/vendor/openio-mic-restored-slot06-fullabi02`. После восстановления
совпали firmware921, штатные hashes, настройки, OTA и существующий audioserver
bind. Системная громкость была 27 до и после.

SmartTube играл до слота; он был поставлен на паузу и команда возобновления
вернула media session в состояние PLAYING. Последующий snapshot уже показал
SmartTube BrowseActivity без активной playback session; поэтому сохранение
самого видеоконтента после аудиоперезапуска не подтверждено. Другие приложения
не запускались. Полный probe: `/tmp/opencode/quasar-mic-install/slot06-fullabi02-mono48-closed.json`;
сводка, runtime, rollback, post-snapshot и media state лежат в том же каталоге.

### Slot08b: Gemini Live на его штатном формате 16 кГц

После свежей подготовки восстановленного stage выполнен отдельный bounded
пробный запуск самого GeminiStation. Android `RECORD_AUDIO` у UID10069 был
разрешён; запуск приложения и Gemini Live WebSocket прошли. По пути MIC/mono,
PCM16/16 кГц `AudioRecord` перешёл в запись. При короткой source lease (ровно
5 секунд, без сохранения PCM) Gemini получил сигнал: в журнале RMS=53/пик=757,
затем RMS=15/пик=118. Появились промежуточные результаты, финальный результат
длиной 43 символа и успешный ответ Gemini с синтезом и воспроизведением TTS.
Это подтверждает весь путь от микрофона Станции через стандартный Android-вход
до распознавания и ответа Gemini; разрешение приложения было не причиной
предыдущего отказа — на тот момент закрытый gate возвращал тишину.

Lease writer завершился с code0 и TTL 5 с; после неё source lease отсутствовала.
Слот откатился с code0, restored stage заархивирован в
`/data/vendor/openio-mic-restored-slot08b-gemini`. Свежий post-snapshot прошёл
все чтения: штатные hashes, firmware921, OTA-блокировки и сервисы аудио
проверены; единственный stock ALSA capture снова RUNNING/16ch/48k. Gemini
закрыт, текущая Activity — системный Home. Активного медиаплеера перед тестом
не было; громкость осталась 26. OpenIO mic после rollback по-прежнему
`disabled`, поэтому этот опыт не оставляет постоянную выдачу источника.

Полные логи Gemini и подтверждение короткой lease: `/tmp/opencode/quasar-mic-install/slot08b-gemini.json`;
runtime — `slot08b-gemini-runtime.json`, post-snapshot —
`post-slot08b-gemini.json`. Контроллер сообщил transient Binder-query warnings
на stderr, но apply/rollback вернули code0; сервисы, штатные hashes и
восстановленный stage независимо проверены после слота.

### Интеграция HAL-маршрута в OpenIO

В OpenIO добавлен APK-бандл проверенной пары HAL/effect и reversible controller.
`RootMicrophoneBridge` проверяет хеши перед установкой в одноразовый stage,
включает маршрут через init-контекст и сохраняет Android `RECORD_AUDIO`/AppOps
проверки для каждого приложения. Аппаратный mute сначала закрывает системный
Android gate, затем отзывает lease. Отдельный root supervisor завершает writer
по stop-marker или смерти OpenIO; опубликованная lease истекает не позднее чем
через 5 секунд. Активный route watchdog требует heartbeat примерно раз в секунду
и делает rollback после 5 секунд без heartbeat; длинное окно относится только
к ограниченному переходу аудиосервисов, пока source gate закрыт.

Host-проверки controller прошли (60 тестов), а C lease helper — 216 contract и
238 CLI/lifecycle checks. Gradle compile и unit tests прошли после настройки
Java 17. Эти результаты проверяют код и bundle, но не заменяют bounded live-тест
именно APK-интеграции; новая версия на Станцию в этом изменении не устанавливалась.

Read-only baseline перед возможным live-тестом сохранён как
`/tmp/opencode/quasar-mic-install/pre-openio-integration-20261212.json`.
На момент снимка OpenIO владел экраном, штатный io держал активный физический
capture, а авто-визуализатор обнаруживал звук. Чтобы не прерывать текущую работу,
APK не устанавливался и аудиомаршрут не переключался; baseline подтвердил, что
firmware, штатные hashes, audio services, root/ADB и OTA-блокировки остались
исходными.

### Повторная проверка root после загрузки

В исходниках обнаружен отдельный отказ включения контроллера: `rootAvailable`
сохранялся после первого setup, а `setController` отказывал без новой проверки.
При этом KernelSU profile для OpenIO UID10017 подтверждён с `allow_su=true`.
Само разрешение не объясняло ранее сохранённую ошибку запуска `su` с EACCES.

Сервис теперь повторяет `id` при явном запросе переключения и выполняет
пропущенную подготовку экрана/ввода. `root_error` отделён от `selinux`, отказ
также возвращается в `controller_error`. `RootShell` использует абсолютные пути
к `su` и пробует следующий только при IOException старта: завершённая команда,
отказ авторизации или timeout не повторяются. Supervisor lease использует ту же
обвязку, сохраняя прежние gate и lifecycle. Параметры init namespace/context
сохранены.

Если повторный probe теряет root у работающего контроллера, локальные выходы
закрываются, а pending release продолжает обслуживаться независимо от кеша root.
Выбор штатного io сохраняется сразу при аварийном возврате управления.

Локальные проверки запуска покрывают восстановление после первого EACCES,
отказ авторизации, timeout без повтора, смену исчезнувшего пути, init-параметры
и проверку UID. Прошли 44 app unit tests (включая 10 новых root checks),
72 domain tests и debug-сборка. Эти проверки проверяют код; устранение первоначального
EACCES в процессе установленного OpenIO ещё не подтверждено. APK на Станцию
в рамках этого исправления не устанавливается.

### Live-проверка APK после разрешения установки

APK установлен через `adb install -r`, с сохранением UID10017 и настроек.
Предыдущий APK, настройки и снимки сохранены в
`/tmp/opencode/openio-device-test/`. Новый сервис получил `root=true` без ошибки;
экран 25×16, кольцо и ввод открылись, четыре переключения OpenIO/stock завершились
успешно. Штатный io не замораживался. Короткий AudioTrack-тест прошёл.

Также проверены pipeline restart, RGB frame sizes (экран 1200 bytes, кольцо 72)
и аварийный force-stop: guard перешёл `SUPPRESSED → RELEASED`, PID аудиосервисов
не менялись. После запуска OpenIO root и управление восстановились.

Первая попытка подключения микрофона обнаружила устаревший hash `control.sh`
в bundle manifest. Проверка целостности остановила её до изменения аудиосистемы.
Манифесты обновлены; проверены все исходные и упакованные APK assets.

Следующая попытка воспроизвела отказ перезапуска audioserver: исходные файлы
восстановлены, но новый audioserver запущен в `u:r:init:s0`, оба audio Binder
services отсутствуют. В логах есть отказ `add_service` и
`security_bounded_transition init → audioserver`. Mountinfo PID1 показал
RAM-копию `/system/bin` с `nosuid`, без ранее описанного per-file exception.
Это реальная недоступность звука, а не только неточное сообщение readiness.

После force-stop OpenIO звук восстановлен явным запуском audioserver с UID1041,
штатными группами и доменом `audioserver`. Затем восстановлен штатный init startup:
через временный nonrecursive bind исходного `/system` под `/data/local/tmp`
проверены hash и label оригинального audioserver; только этот файл подставлен
отдельным read-only ext4 bind без `nosuid`. Временный directory bind удалён.
Ручной экземпляр остановлен, init запустил PID11626 в `u:r:audioserver:s0`.
HAL9077 остался под init; оба Binder services доступны, физический поток снова
16 каналов/48 кГц с растущими указателями. Journal reconciled как `restored`
после восстановления штатного init-состояния, без подмены readiness.

Все проверенные hashes `/vendor`, `/odm` и audioserver исходные. AVB остаётся
`green/enforcing/locked`, vbmeta digest и boot_id не менялись. Записи в защищённые
разделы, partition remount, reboot и изменения SELinux policy не выполнялись.
Описанный per-file bind существует только в RAM и пропадёт при загрузке.

Foreground probe обычного MIC/mono48 был прерван `onPause` при захвате фокуса
dream window; его `ready`-результат не подтверждает запись. После отмены probe
штатный HAL и capture продолжали работать. Для Cast активного сеанса воспроизведения
в media_session не было; сеть VALIDATED. Проверка звука не доказывает устранение
прежней буферизации Cast.

### Readiness и повторная live-проверка

Добавлена независимая read-only команда `control.sh readiness`: проверяет
init context/namespace, управляющие свойства init, единственные PID обоих
аудиосервисов и их SELinux domains, эффективный mount audioserver (наиболее
длинное совпадение пути) и оба Binder services. `nosuid` у эффективного mount
отклоняется до создания trial journal, watchdog и остановки звука. Приложение
вызывает её до восстановления/архивации/установки stage; controller повторяет
проверку перед apply. После запуска служб проверяются также их домены.
Автоматического изменения mounts или policy эта проверка не выполняет.

Прошли 28 host regressions readiness/manifest, 44 app tests и 72 domain tests.
APK собран и подпись проверена; каждый microphone asset внутри APK побайтно
совпал с исходником. Сборка установлена через `adb install -r`.

На восстановленном init baseline readiness прошла. Включение через HTTP
завершилось 200: HAL15784 и audioserver15870 в штатных доменах, оба Binder
services доступны, phase `active`. Отдельный процесс OpenIO UID10017 открыл
обычный MIC/PCM16/mono16 AudioRecord, permission и AppOps разрешены. В
AudioFlinger одновременно активны штатный input54 (16ch/48k, io PID4316,
session9) и input70 (mono16, PID16482). Physical ALSA owner16279 принадлежит
HAL; поток16/48 продолжает идти. Source lease64bytes и её supervisor/writer
существовали. Однако 8000 samples через `/api/mic.pcm?ms=500` оказались нулевыми:
RMS0/peak0. Это подтверждает открытие/чтение Android input, но не передачу
физического сигнала. Сохраняются только метрики, PCM на диск не записывался.

Отключение через HTTP завершилось 200; AudioRecord закрыт, lease отозвана,
stage архивирован. HAL24678/audioserver24728 запущены init в правильных доменах,
Binder доступен, штатный io PID4316 сохранился. Физический поток16/48 возобновился;
backing inodes primary491/effect663 относятся к исходному `/vendor`, memfd
OpenIO и trial mounts отсутствуют. Visualizer восстановился после restart.
Hashes защищённых файлов, AVB properties/digest и boot_id совпадают с baseline.
Микрофонный passthrough оставлен выключенным до выяснения причины нулевых данных.

Дамп уточнил источник нулей: input70 был подключён к device11 Omni Remote
(`AUDIO_DEVICE_IN_REMOTE_VOICE`), а не к synthetic Built-In Mic. Логи содержат
`read operation failed: -1` и `rcuvoice_fill_silent 2048`. Vendor policy имеет
ветвь перенаправления preferred Built-In Mic при PCM16/mono16k с учётом
`persist.vendor.tv.last_remote_vidpid` (на устройстве `057a006f`). Успешный
`setPreferredDevice()` поэтому не подтверждает реальный выбранный вход.
48k mono избегает этой ветви; предыдущая ordinary-UID48k проба с той же парой
proxy уже дала ненулевой сигнал и нули после истечения lease (slot07b).

Первая app-проба mono48 завершилась ошибкой старта AudioRecord и штатным
отключением в finally. Логи показывают, что proxy HAL/audioserver уже были
остановлены watchdog до открытия reader; попытка шла против stock replacement.
Это не проверка доставки через mono48 proxy. В контроллере обнаружены две гонки:
`now` читалось до обновляемой lease, а `active` публиковался до её обновления.
При смене секунды возможна ложная проверка `now < lease`, а после подготовки —
проверка старой lease с новым лимитом5с. Исправление требует согласованного
снимка под lock и атомарного перехода в active со свежим сроком.

**Остановка испытаний перед ручной перезагрузкой.** После неудачной mono48
пробы пользователь снова сообщил об отсутствии звука. Read-only снимок
23:17:57 показывает прежние HAL30427/audioserver30468 в ожидаемых доменах,
обе Binder-службы доступны, stock physical capture owner30785 продолжает идти,
stage отсутствует. Это не подтверждает работу воспроизведения: пользователь
звук не слышит, а причина повторного отказа остаётся открытой. Crash buffer
в этом снимке пуст. Последнее подтверждённое состояние passthrough — false.
Пользователь сообщил, что перезагружает Станцию; все live-пробы остановлены.
Исправления гонок watchdog и проверки liveness пока только в исходниках,
не установлены. Установленный APK mono48 имеет SHA256
`9013349cb266f75d3eb89076245d07ee974bc3cc46295fab60980e1c0c67a545`;
`dist` сохраняет предыдущую проверенную сборку `a89dd070…`.
После загрузки сначала требуется проверить штатное воспроизведение;
новая активация микрофона не должна предшествовать этой проверке.
Локально после остановки live-проб прошли45 app,80 domain и63 host tests;
debug APK собран и подпись проверена. Кандидат с watchdog/liveness исправлениями
сохранён в `/tmp/opencode/openio-device-test/local-watchdogfix-candidate.apk`,
SHA256 `a0df528223e5c87ffac7baef9ba29e1ac549cbad7a0f4cd3dd2f9dfa0b04d765`.
Он не установлен и не заменяет `dist`; аппаратная проверка отсутствует.

**Обновление после ручной загрузки, 2026-12-13.** По запросу пользователя
установлена сборка с исправлениями кольца/автозапуска и накопленными локальными
watchdog/liveness изменениями, SHA256
`0ded8d20688c31b9c9c47c660ed40093b7099011fba51b2db2e9ccb193e5898f`.
Этот APK совпадает с `dist`. Passthrough сохранён выключенным; никаких новых
микрофонных apply/capture-проб не проводилось. Аудиослужбы не перезапускались
и сохранили PID3140/3689. AVB и vendor hashes сохранились; boot ID после ручной
перезагрузки — `ef6b04b2-5052-4521-9e96-c84bac0efc4b`.
Отдельная разрешённая установка ELF-автозапуска в `/odm` описана в
`boot-openio-gemini.md`. Она не меняет выводы о прежнем отказе звука.

Для Cast сохранены retained `media.metrics`: 27 из38 треков UID10071 имеют
underrun counters. Большинство соответствуют21–107мс суммарных кадров, максимум
21712/44100≈492мс. Их timestamps предшествуют обнаруженному отказу audioserver;
player/codec errors receiver в retained records отсутствуют, часть записей
истекла. Эти counters не устанавливают причину буферизации и не обосновывают
изменение сети или кодеков без воспроизведения с реальным sender.

## Повторные записи Gemini и source lease, 2026-12-14

После реализации процессного Stop штатного SDK OpenIO стал физическим
producer: MIC/PCM16, index mask `0xffff`, 48 кГц. `setPreferredDevice()` удалён:
на этом vendor HAL он переоткрывает вход с несовместимым форматом. Actual
Built-In Mic проверяется после start и при чтении. Канал 0 непрерывно
пересчитывается в mono16 для HTTP/IPC; отдельный mono-вход Gemini получает
сигнал через HAL tap. При работающем SDK producer принадлежит SDK, а OpenIO
открывает mono-клиент только по запросу PCM.

При остановленном SDK подтверждены ALSA `RUNNING`, активный physical input510,
session1049/UID10017 и AudioFlinger `Sil n`. Шесть последовательных проб по
8000 samples дали ненулевой PCM (RMS112–1081). HAL31175/audioserver31261
сохранили PID в этих пробах. Это подтверждает захват физического потока, но
не устойчивость отдельного Android-клиента.

Пользователь сообщил «1 раз смогло услышать И ВСЕ». Установка и переключения
контроллера приостановлены, панель оставлена пользователю. Read-only журнал
показал успешные новые диалоги в23:55:32,23:58:53,23:59:50 и точные нули в
продолжении23:59:05. WebSocket1011 при продолжении00:00:03 — отдельный
наблюдавшийся отказ, данным исправлением не объясняется. Во время записи
00:02:11 policy показала отдельный Built-In Mic input678/session1545/UID10069,
MIC/mono16. Таким образом, это наблюдение не подтверждает Remote Voice как
причину текущего сбоя.

Восстановлены исходники установленной пары из успешных исторических patches.
Обе библиотеки пересобраны байт в байт с прежними assets: primary `115c1176…`,
effect `34c01644…`. Исходники, host checks и воспроизводимая offline-сборка
теперь находятся в `tools/microphone/native/`.

Локальный тест воспроизвёл конкретный дефект. `lease_check()` сохраняет
последний проверенный срок, а same-generation renewal принимается только
до истечения этого сохранённого срока. Проверка вызывалась только при
виртуальном чтении. Во время TTS/паузы больше пяти секунд writer продолжал
обновлять файл, но HAL не наблюдал обновлений; следующая запись закрывала
gate по старому сроку. Новый generation мог временно вернуть выдачу. Read-only
чтение памяти HAL также обнаружило `allowed=0` при существующей свежей lease;
оно поддерживает гипотезу, но само по себе не доказывает причину каждого отказа.

Исправление вызывает существующий `allow_delivery()` под gate mutex перед
каждым физическим stock read. При непрерывном producer HAL видит продления
между записями. Правила `lease.c`, revoke/replay, TTL, hardware/system mute и
очистка старого PCM сохранены. Тест с физическим чтением и renewal одного
generation, тремя паузами по6,1с и повторным открытием mono16 падает на прежнем
коде и проходит после исправления. Прошли все primary и effect ASan/UBSan
проверки, ARM32 layout/link, проверка exports, ELF и внешнего effect identity.

Новая primary SHA256:
`247269fe0460646c3f1c98df929653f55261501d2067e3913c7253c49e180073`.
Matching effect SHA256:
`a46acccb80de36e3bbacafd47469a3338a86a8b958b7cd4a21a303ad503e3145`.
Бандл и контрольные суммы обновлены. По команде пользователя «ставь» новый
APK установлен с сохранением всех ключей настроек. Обе библиотеки загружены
в HAL6677, audioserver6921 работает, маршрут `active`, ALSA `RUNNING`.
Чтение физического PCM дало ненулевые samples (RMS916–952, peak4780).
Boot ID не изменился. Результаты пользовательского Gemini-теста выше относятся
к прежней паре.

## Отдельные записи Gemini и запуск SDK, 2026-12-14

С OpenIO в режиме управления экраном проверены два цикла Start/Stop. При
Start OpenIO закрыл свой 16-канальный `AudioRecord`. Во втором прогоне SDK
PID 10321 открыл Built-In Mic 1630, session 2385, UID 10039, PCM16, 48 кГц,
mask `0x8000ffff`. AudioPolicy показала `open count=1`, `active count=0`.
AudioFlinger показал `Standby: yes`, ноль активных клиентов и ноль кадров.
Повторные открытия index16 получили `Device or resource busy`, затем
`AudioRecord` сообщил status −22. Первые отказы предшествовали открытию
mono-входа OpenIO и любой передаче экрана Gemini. Три обращения к
`/api/mic.pcm?ms=1000` вернули только нули при `route_active=true` и снятом
mute. Запросы могут читать перекрывающиеся участки буфера.

В `tools/microphone/native/primary/proxy.c` первый физический descriptor
удерживает `builtin_open` до `input_close`, включая standby. Попытка открыть
второй index16 возвращает `-EBUSY`. Это защищает единственный физический
поток. Без чтения первым владельцем копия для mono-клиента не пополняется.
Почему SDK оставляет первый `AudioRecord` неактивным, пока не установлено.
`sdk.running`, `sdk.guard_running` и `mic.route_active` сами по себе не
подтверждают наличие PCM.

После Stop watchdog восстановился. OpenIO снова открыл физический вход 2750,
session 3521, UID 10017, `active count=1`, ALSA `RUNNING`. RMS физической
записи составил около 138. Тест в процессе GeminiStation с обычным
`RECORD_AUDIO` три раза создал и освободил независимый `AudioRecord`
с параметрами Gemini Live (MIC, PCM16, mono, 16 кГц). Между закрытием и
следующим открытием Android зарегистрировал паузы 11,606 и 7,519 с.

| Момент | Session | Built-In Mic | Отсчётов | RMS | Пик |
| --- | ---: | ---: | ---: | ---: | ---: |
| До передачи | 3529 | 5 | 24 000 | 12,08 | 49 |
| Пока Gemini рисовал на обоих выходах | 3537 | 5 | 24 000 | 12,17 | 47 |
| После возврата часов | 3545 | 5 | 24 000 | 12,96 | 56 |

В этом тесте сохранялись только метрики. Отдельно при записи демонстрации
через динамик Станции воспроизвели вопрос. Gemini Live распознал «столицы
Франции», модель ответила «Столица Франции — Париж.». Из-за HTTP 429 при
синтезе тестовая сборка воспроизвела заранее записанную озвучку Gemini.
В установленном обычном APK этой записи и тестовых обработчиков нет.

Во время проверки HAL 6677 и audioserver 6921 сохранили PID. Для переключения
SDK выбрали время без активного воспроизведения. Отдельной проверки требуют
аппаратный mute/unmute, продолжения диалога с облачным распознаванием,
передача микрофона после Start, смена процесса при активном Cast и восстановление
после смерти владельца или перезагрузки.

## Отказ после 64 открытий, 2026-12-14

Время запуска HAL 6677 сопоставили с `dumpsys media.metrics`. С его запуска
прошло ровно 64 успешных открытия MIC/mono (59 при 16 кГц и 5 при 48 кГц),
затем 12 последовательных отказов с кодом −22 на момент замера. Разрешение
`RECORD_AUDIO` действовало, AppOps разрешал запись, оба mute были сняты.
Физический поток OpenIO продолжал получать сигнал. В одном из последующих
диалогов запасной `VOICE_RECOGNITION` у Gemini открыл вход `0x84000000`
(Remote Voice, source 6) вместо `0x80000004` (Built-In Mic, source 1).
При таком выборе источника встречались записи с нулевым пиком.

В primary сохранялись идентификаторы закрытых виртуальных входов и патчей,
чтобы поздние вызовы Android не попадали в штатный HAL. У каждого списка
было 64 места на весь срок работы HAL. Новые идентификаторы после заполнения
отклонялись с `-ENOSPC`. Воспроизвели отказ на исходной реализации при
нескольких патчах на один вход. Теперь списки увеличиваются по мере надобности
и освобождаются при закрытии устройства. Каждый идентификатор занимает четыре
байта без учёта запаса ёмкости. Обработка PCM не выделяет память под списки.

Под ASan/UBSan прошли 512 открытий и 1536 циклов создания и удаления патча,
включая проверки запоздалых вызовов и пропуск штатных идентификаторов.
Прошли проверки mute, lease, эффекта, ARM32 и ELF. В отсутствие активного
воспроизведения через настройки OpenIO повторно включили передачу микрофона.
Замена APK сама по себе сохраняет уже работающий маршрут. После переподключения
проверены обе загруженные библиотеки и прежний boot ID. HAL получил PID 20553,
audioserver — 20819.

| Библиотека | SHA256 |
| --- | --- |
| Primary | `11e00b7b81bc08687923f0b021c59109a71df8b165d6dd855a6809f57fb779dc` |
| Effect | `35e9b3f71674a950aa9b29417f64a8087e19be1496c22567ca7fe7335be03a91` |

### Повторная проверка на устройстве

С новым primary тест `open70` завершился успешно. Устройство 5 (Built-In Mic)
дало ненулевой PCM в каждой из 70 независимых записей по 6400 отсчётов.
`dumpsys media.metrics` подтвердил 70 открытий MIC, mono, 16 кГц. На 65-й
записи (session 529) RMS составил 215, пик 970. На 70-й (session 569) RMS
составил 216, пик 762. Проверка прошла прежнюю границу отказа.

У виртуального mono-входа по-прежнему один активный клиент. При попытке
записать звук одновременно с Gemini второй `AudioRecord` может получить
`createRecord() checkRecordThread_l failed` и `-22`. Отдельный UID не устраняет
конкуренцию. Поэтому повторную проверку микрофона во время передачи дисплеев
на сборке с Binder прервали, тестовые пакеты удалили. Для текущих диалогов
используем журнал Gemini и состояние уже работающего захвата OpenIO. Запуск
`am instrument` с целью `ru.geministation` завершает процесс активного диалога.

### Пропуски при работающем микрофоне

В двух диалогах до обновления распознавателя Gemini открыла вход, получила
ненулевой PCM и отправила накопленные до подключения 1900 и 1000 мс звука.
Расшифровка не пришла за 9549 и 8237 мс соответственно. Первый такой случай
предшествовал тестовой записи примерно на 44 с. В успешных диалогах было по
5, 8 и 9 промежуточных результатов. В отдельных случаях уже после успешной
расшифровки запрос озвучки завершался с `Gemini TTS: HTTP 429`.

После освобождения аудиофокуса перед продолжением наблюдался рост RMS
до 527–681. Речь удавалось распознать и при RMS 67–118. По одному уровню
нельзя отличить речь от музыки. На Станции Макс Gemini теперь проверяет тип
встроенного входа, повторяет открытие MIC при занятости, уменьшает бас и
усиливает тихий сигнал. При включённом приглушении фокус сохраняется между
успешной озвучкой и следующей репликой. В журнале отдельно видны длительность
PCM, участки цифровой тишины, окончание ввода и приход текста. Влияние этих
мер на долю распознанных фраз при воспроизведении требует проверки на речи.
