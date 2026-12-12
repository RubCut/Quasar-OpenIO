# Микрофон build 921: результаты исследования

Эти результаты дополняют [проверки 0.4.0](validation-0.4.0.md).
Они не включают рабочий backend: установленная 0.4.0 продолжает отклонять
опасный динамический recorder mix до запуска helper.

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
