# heap-mapper

`heap-mapper` — прототип генератора тестовых данных для проверки путей
выполнения функций на языках C и C++, которые работают с динамическими
структурами данных.

Прототип принимает описание пути в формате JSON либо ограниченно анализирует
исходный C/C++-файл через Joern. Он строит модель памяти, подбирает значения
указателей и полей, а затем генерирует тестовые данные или harness.

Прототип реализован на Java 21. Legacy JSON-режим генерирует C11; source pipeline
дополнительно умеет исполнять ограниченное подмножество C++17.

## Назначение

Прототип строит конкретные входные данные, необходимые для выполнения
выбранного пути программы. Поддерживаются:

- односвязные, двусвязные и циклические списки;
- деревья и другие самоссылочные структуры;
- нулевые указатели и алиасы;
- ограничения равенства и неравенства указателей;
- ограничения на целочисленные поля;
- нарушения `null dereference`, `use-after-free` и `double free`.

После обработки пути прототип возвращает один из статусов:

| Статус | Значение |
| --- | --- |
| `SAFE` | входные данные построены, нарушение не обнаружено |
| `UNSAT` | ограничения пути являются противоречивыми |
| `VIOLATION` | построен вход, приводящий к ошибочной операции |
| `UNSUPPORTED` | путь пока не поддерживается прототипом |
| `TIMEOUT` | превышено время выполнения |
| `COMPILE_ERROR` | сгенерированный C-код не удалось скомпилировать |

## Требования

- JDK 21;
- Apache Maven;
- GCC или Clang.

Для команды `analyze-source` дополнительно требуется Joern `v4.0.662`. Clang
нужен для C++17 eligibility даже без `--execute`; режим исполнения также требует
Clang с AddressSanitizer.

Сборка проекта:

```bash
mvn clean package
```

Исполняемый JAR создаётся по адресу:

```text
target/heap-mapper-1.0.0-all.jar
```

## Применение

### Запуск с JSON-путём

Пример полного цикла генерации и выполнения теста для бинарного дерева:

```bash
java -jar target/heap-mapper-1.0.0-all.jar \
  examples/binary_tree.json \
  --out generated/tree.c \
  --target-source examples/targets/inspect_tree.c \
  --run
```

В результате создаётся файл `generated/tree.c` с кодом подготовки входных
данных. Он компилируется вместе с целевой функцией из
`examples/targets/inspect_tree.c`. Полученная программа сохраняется в
`generated/tree` и запускается автоматически.

По умолчанию используется GCC. Компилятор и путь к исполняемому файлу могут
быть переопределены:

```text
--compiler clang --executable generated/tree-test
```

Параметр `--target-source` задаёт файл с целевой функцией. Параметр `--run`
запускает собранный тест и проверяет сообщения санитайзеров. Если эти
параметры не указаны, создаётся только C harness.

Этот режим сохранён без изменений: первый позиционный аргумент остаётся
JSON-файлом нормализованного пути.

### Анализ исходного C/C++-файла

Команда `analyze-source` строит один CPG, получает каталог поддерживаемых целей
и независимо подготавливает результат для каждой уникальной цели:

Во всех примерах `JOERN_CLI` — путь к каталогу установленного Joern `v4.0.662`.

```bash
java -jar target/heap-mapper-1.0.0-all.jar \
  analyze-source examples/source/uaf_cell.c \
  --joern-cli "$JOERN_CLI"
```

Для подготовки с последующей компиляцией и исполнением исходной программы:

```bash
java -jar target/heap-mapper-1.0.0-all.jar \
  analyze-source examples/source/uaf_cell.c \
  --joern-cli "$JOERN_CLI" \
  --execute
```

Путь к Joern можно задать системным свойством вместо CLI-опции:

```bash
java -Dheapmapper.joern.cli="$JOERN_CLI" \
  -jar target/heap-mapper-1.0.0-all.jar \
  analyze-source examples/source/uaf_cell.c
```

Успешный запуск печатает в `stdout` ровно один компактный JSON-документ.
Ошибки аргументов, недоступные файлы и ошибки запуска команды направляются в
`stderr`. Отчёт содержит `mode`, число найденных кандидатов, стабильный список
дедуплицированных целей, локальный статус `preparation`, опциональный статус
`execution` и timings. Ошибка одной цели не останавливает остальные цели.
Наличие цели в отчёте или её достижение не обозначает подтверждённый дефект;
наблюдения sanitizer и их корреляция записываются отдельно.

### Сохранение наблюдений и проверка исходника

После сборки JAR можно сохранить тот же JSON, который CLI печатает в stdout:

```bash
java -jar target/heap-mapper-1.0.0-all.jar analyze-source \
  src/test/resources/frontend/cpp_nullptr.cpp --joern-cli "$JOERN_CLI" \
  --execute --output-dir observations/run-01
java -jar target/heap-mapper-1.0.0-all.jar verify-source \
  observations/run-01/report.json src/test/resources/frontend/cpp_nullptr.cpp
```

`JOERN_CLI` в примере — путь к каталогу установленного Joern. Без `--execute`
сохраняется результат подготовки. Выходной файл — `report.json`; Linux-файловая
система каталога должна поддерживать hard links. Файл публикуется целиком,
существующий отчёт не перезаписывается. `report_storage.status=SAVED` относится
только к записи отчёта. При ошибке записи CLI возвращает 1 и выводит в stdout
полученные результаты с `report_storage.status=FAILED` и диагностикой.
Ошибки до получения пакетного результата по-прежнему выводятся в stderr.

В отчёте `source_sha256` — хеш байтов исходной единицы трансляции при построении
CPG, `compile_standard` — стандарт языка для исполнения (даже если компиляции
не было). В пределах версии файла `target_id` обозначает функцию и координаты
цели. Для сопоставления запусков используйте также идентичность файла и его хеш.
`preparation` содержит статус и причину отказа отдельно для каждой цели.
`execution` дополняет их результатами имевшего место запуска:

- `compilation`, `run`, `target_reach` и `path_verification` — разные наблюдения;
- `stage_outcome` сохраняет точный исход стадии, в частности `TIMEOUT`,
  `COMPILE_ERROR`, `UNSUPPORTED` или `TEST_FAILURE`; `stage_exit_code` — код,
  сообщённый стадией, не обязательно код тестовой программы;
- `observed_error_kind` — распознанный вид сообщения ASan либо `null`;
  `diagnostic_correlation` отдельно описывает его привязку к цели;
- `expected_class_match=NOT_EVALUATED`: независимая разметка класса ошибки
  этим интерфейсом не проверялась. Ненулевой код процесса не является диагнозом.

`ClangTargetLocator.locate` проверяет вид AST-операции и точную позицию.
`ExecutableStage` вставляет вызов маркера перед содержащим её statement во
временной копии. Harness определяет функцию печати маркера, но сам не вызывает
её при входе или возврате. Маркер свидетельствует о достижении точки перед
операцией, не о завершении операции или прохождении всего пути. Корреляция
ASan использует исходный файл и **строку**, а не колонку стека: разные операции
на одной строке нельзя различить по одной такой диагностике.

`verify-source` сравнивает хеш с файлом, **явно указанным проверяющим**, и не
нуждается в Joern или компиляторе. В stdout выводится JSON с `source_integrity`:
`MATCH` (exit 0), `MISMATCH`, `SOURCE_MISSING`, `SOURCE_ERROR` или `REPORT_ERROR`
(exit 1). Ошибка аргументов — exit 2. Сравнение предполагает доверенный отчёт;
оно не аутентифицирует его, не проверяет заголовки или среду сборки и не
переисполняет тест.

### Файлы безопасного контрольного теста

Для `--execute --output-dir` приведённая выше команда на `cpp_nullptr.cpp`
сохраняет контрольный тест в `observations/run-01/targets/target-001/`.
Полный пакет контрольной цели публикуется, как только подготовлен harness,
до его компиляции и независимо от будущего исхода исполнения.
Сохранение **графа** для контрольного пути происходит раньше. После
подготовки пакета целей и до первого вызова исполнителя `analyze-source`
сохраняет существующий `GeneratedTestData`, если статус модели `SAFE`, цель —
чтение поля или одиночное освобождение, а операции до цели — ограничения, чтения
и присваивания локальному указателю. Например, у `free_linked.c` в графе два
связанных объекта: освобождение выполняет целевая функция, а вход хранится в
состоянии до вызова. Это свойство пути, а не утверждение обо всём исходнике.
Без `--execute` или при отказе до формирования harness остаётся `test-data.json` со статусом
`GRAPH_ONLY`. Поля `test_data_sha256` и `directory` позволяют найти и проверить
этот файл. Такой результат сам по себе не пригоден для отдельной сборки.

С `--output-dir` для каждого `GENERATED` ещё до запуска вычисляется
`generated_graph_sha256` по JSON-представлению начального графа. Сортируются
ключи JSON-объектов, но сохраняются порядок узлов и объявленных полей. Этот
хеш идентифицирует вход и не означает, что он сохранён или независимо проверен.
При раннем отказе от публикации `reason_detail` уточняет причину. Для принятого
контрольного графа подготовка harness также сохраняет исходник с проверкой SHA-256
CPG (`source_snapshot=SAVED`) и инструментированную копию (`instrumented_source=SAVED`,
`instrumented_source_sha256`) **до компиляции**. При ошибке сборки `execution.compiler_diagnostic`
содержит сокращённое сообщение компилятора/линковщика. В частности, пример
`src/test/resources/executable/control_link_error.cpp` доходит до линковки, а
после ошибки весь пакет остаётся со статусом `SAVED`.
Пример `control_compile_error.cpp` доходит до более раннего отказа самого Clang:
включённый файл и harness определяют `main` в одной единице трансляции.

`harness_preparation` различает `NOT_ATTEMPTED`, `NOT_PREPARED` (попытка была,
но временный harness не подготовлен) и `PREPARED`; `harness` отражает запись
постоянной копии. Даже `PREPARED` не означает, что компиляция удалась.
`NO_GENERATED_DATA` относится к отказу подготовки входа; причина
`OUTSIDE_CONTROL_SUBSET` относится к сформированному входу, для
которого ранний экспорт не предусмотрен. Причины отказов исполнения остаются
в `execution`.

| Файл в каталоге цели | Содержание |
|---|---|
| `test-data.json` | Начальное состояние из `GeneratedTestData`: корень, тип структуры, объекты, целые поля, ссылки по логическим ID или JSON `null`. Повторяющийся ID ссылки означает тот же объект. |
| `source.cpp` | Байты исходника исполнения, проверенные по SHA-256 исходника CPG. Для C — `source.c`. |
| `instrumented.cpp`, `harness.cpp` | Тексты, использованные при сборке. Harness включает соседний инструментированный файл по относительному пути. В C оба имеют расширение `.c`. |
| `metadata.json` | Цель и позиция, язык, стандарт, SHA-256 четырёх файлов, `compile_argv` для запуска из каталога цели, параметры ASan, статусы генерации, хранения, сборки и запуска. |

После копирования каталога безопасной C++17-цели его можно проверить вручную
(из каталога с `harness.cpp`, в той же среде Clang):

```bash
clang --driver-mode=g++ -std=c++17 -O0 -g -Wall -Wextra -fno-omit-frame-pointer \
  -fno-pie -no-pie -fsanitize=address -fno-sanitize-recover=all harness.cpp -o test-program
ASAN_OPTIONS=detect_leaks=0:halt_on_error=1 ./test-program
```

Для безопасного C11-примера `examples/source/guarded_cell.c` выберите в отчёте
сохранённую цель на строке 19. В `compile_argv` используются `-std=c11` и
`harness.c` без `--driver-mode=g++`. Поле `dependency_closure=NOT_VERIFIED`
означает, что пользовательские заголовки, библиотеки и другие единицы трансляции
не собираются. Абсолютный путь в `#line` обозначает диагностическую позицию,
не файл для `#include`. Переносимость проверена для двух указанных контролей.

`targets[].artifacts` раздельно описывает сохранение входа и harness. `SAVED`
для всего пакета выставляется только после записи метаданных. При отказе записи
CLI оставляет уже записанные файлы, возвращает 1 и сообщает `FAILED`; сборка
этой цели не начинается. `NOT_EXPORTED` отличается от ошибки хранения. Используйте
собственный свежий каталог на запуск: компонент `targets` резервируется целиком,
существующий каталог или символическая ссылка на этом месте не используется.

После сверки четырёх SHA-256 пакет завершает запись `metadata.json` со
статусами сборки и запуска `NOT_ATTEMPTED`. После сборки и после исполнения
файл атомарно заменяется в том же каталоге. При отказе обновления предыдущая
версия сохраняется; `artifacts.metadata_update=FAILED` и `metadata_diagnostic`
объясняют расхождение с более свежим результатом `execution`.

При ошибке первичной публикации `retained_workspace` указывает на оставленный
рабочий каталог, а `recovery_directory` и `recovery_status` описывают попытку
создания отдельной проверенной копии. Эти временные каталоги следует удалить
после восстановления. Даже успешная резервная копия не меняет статус ошибки
по запрошенному пути.

### Независимый replay контрольного пакета

После выхода генератора можно перенести каталог цели и получить новое наблюдение:

```bash
java -jar target/heap-mapper-1.0.0-all.jar replay \
  observations/run-01/targets/target-001 --output-dir observations/replay-01 \
  --compiler /usr/bin/clang --compile-timeout-ms 30000 --run-timeout-ms 10000
```

`--output-dir` обязателен: это **новый** каталог вне пакета. Последние три опции
необязательны; по умолчанию используются `clang`, 30 секунд на сборку и 10 секунд
на запуск. `--compiler` задаёт одно имя или путь к Clang-совместимому драйверу,
не командную строку. Ограничения времени задаются в миллисекундах (1…86400000).

Нужен полный пакет 2B.3: `metadata.json`, `test-data.json` и тройка `source`,
`instrumented`, `harness` с расширением `.c` для C11 или `.cpp` для C++17.
Команда проверяет манифест подготовленного контроля и SHA-256 всех четырёх
файлов по тем же байтам, из которых собирает тест. Оригинальная позиция в
`target.location.file` — только provenance. Дополнительные файлы пакета,
включая старый `test-program`, не используются. Символические ссылки вместо
компонентов пакета не принимаются. Лимит манифеста — 1 МиБ, отдельного файла —
8 МиБ. Поддерживаются генерируемый include соседнего `instrumented.*` и обычные
системные `#include <имя>`; дополнительные локальные заголовки не собираются.

Replay сам выбирает флаги, опрашивает `--version`, компилирует во временном
каталоге и запускает новый бинарник. `compile_argv`, `runtime_environment`
и исход исполнения из манифеста не управляют процессом. Логи пишутся раздельно:

```text
replay-01/
├── replay-report.json
├── compiler.stdout.log
├── compiler.stderr.log
├── execution.stdout.log
└── execution.stderr.log
```

JSON также выдаётся на stdout. `load`, `integrity`, `prepare`, `compiler_version`,
`compilation`, `execution` имеют отдельные статусы и время предпринятых стадий.
`NOT_ATTEMPTED` и пустой лог означают, что соответствующий процесс не запускался;
пустой лог возможен и при успешном запуске. `target_reached=null` — нет наблюдения,
`false` — точный маркер этого harness не найден в stderr. Отчёт включает ожидаемые
и вычисленные хеши, фактические argv сборки, версию драйвера, exit codes, признаки
тайм-аута и краткую диагностику. При тайм-ауте код процесса не подменяется кодом теста.

`outcome=TARGET_REACHED` требует маркера, кода 0 и отсутствия наблюдаемой ошибки
ASan. Среди других исходов — `PACKAGE_ERROR`, `INTEGRITY_MISMATCH`, `TECHNICAL_ERROR`,
`COMPILE_ERROR` (включая линковку), `NONZERO_EXIT`, `TARGET_NOT_REACHED`,
`ASAN_REPORTED`, `COMPILATION_TIMEOUT`, `EXECUTION_TIMEOUT` и превышение лимита
вывода. CLI возвращает 0 для `TARGET_REACHED`, 1 для отрицательного наблюдения
или технической ошибки, 2 при ошибке аргументов. Если каталог вывода нельзя
зарезервировать, новый отчёт туда не записывается.

Это нативный запуск **доверенного** кода на Linux с Clang/ASan, с ограничениями
времени и размера вывода; рабочий каталог не является песочницей. SHA-256
проверяет целостность относительно предоставленного манифеста, не происхождение
пакета. Маркер подтверждает достижение точки перед операцией, не весь путь и
не допустимость графа. Replay относится к тестам heap-mapper-agent; наблюдения
UnitTestBot и KLEE для четырёх пилотных функций получаются [отдельными адаптерами](docs/experiment-adapters.md)
из исходного GoogleTest и KTest. Там приведены команды, общий профиль и поштучные свидетельства.

### Условия будущего сравнения

Предварительная внешняя [выборка функций](docs/experiment-selection.md),
[машиночитаемые задачи и профили](docs/experiment-selection.json) и
[протокол сравнения](docs/experiment-protocol.md) фиксируют область входов,
знаменатели, режимы информирования и условия допуска к основному исследованию.

Для отдельной оценки сохранённого входа используйте `validate-graph`:

```bash
java -jar target/heap-mapper-1.0.0-all.jar validate-graph \
  observations/run-01/targets/target-001/test-data.json \
  --requirements docs/experiment-input-list.json --output-dir observations/validation-01
```

Без `--requirements` проверяется только представление графа. Отчёт
`validation-report.json` разделяет `representation` и `task`; он не требует
успешного replay. Формальная модель, статусы и правила адаптации KTest и
GoogleTest описаны в [области входов](docs/experiment-input-domain.md).

Методологическая основа — [Test-Comp 2026](https://test-comp.sosy-lab.org/2026/rules.php).
Здесь единица исследования — функция с входной динамической структурой.
При использовании внешнего корпуса следует фиксировать ревизию оригинала,
переход от исходной задачи к функции и все адаптации; прямой вызов функции
не устанавливает достижимость входа из оригинального `main`. Для сравнения
нужны независимые разметка и валидация тестов, одинаковые лимиты ресурсов для
обоих генераторов, единая конфигурация без настройки по конкретной программе
и раздельные результаты C11 и C++17. Проверка хеша решает только задачу
идентификации исходника в этом протоколе.

### Ограниченный C++17 MVP

`analyze-source` принимает `.cc`, `.cpp` и `.cxx` как C++17 translation units.
Для генерации без исполнения:

```bash
java -jar target/heap-mapper-1.0.0-all.jar \
  analyze-source src/test/resources/frontend/cpp_nullptr.cpp \
  --joern-cli "$JOERN_CLI"
```

Для генерации, компиляции и исполнения того же поддерживаемого исходника:

```bash
java -jar target/heap-mapper-1.0.0-all.jar \
  analyze-source src/test/resources/frontend/cpp_nullptr.cpp \
  --joern-cli "$JOERN_CLI" \
  --execute
```

C++17 MVP допускает одну глобальную неперегруженную целевую функцию вида
`void target(T *)`, где `T` — complete aggregate, trivial, trivially destructible
и standard-layout `struct`. Поля должны быть публичными non-static `int` либо
raw self-pointer; требуется хотя бы одно self-pointer поле. Target и полное
определение root `struct` должны быть прямыми source-local объявлениями, а не
находиться в `extern "C"` wrapper или только в подключённом header. Harness
сначала value-initializes все объекты через `new T{}`, затем заполняет
scalar/pointer поля и связи, включая `nullptr` и циклы. После обычного возврата
target каждый harness-owned объект удаляется ровно один раз через `delete`.

Eligibility gate отклоняет классы, inheritance, пользовательские special
members, методы, non-public/static/bit fields, default member initializers,
references, smart pointers, namespaces, templates, overloads, variadics,
неподдерживаемые поля, а также `new`, `delete`, C `free` и object construction
внутри target. Такие цели получают `preparation.status=UNSUPPORTED` с
`reason_code`; это не `TECHNICAL_FAILURE`, и execution для них пропускается.
C++ target `free` также не материализуется через `new`/`delete` harness.
Аварийный exit процесса Clang классифицируется отдельно как технический сбой.

## Схема работы

Работа с прототипом состоит из следующих этапов:

1. Статический анализатор обнаруживает потенциально ошибочный путь.
2. Условия и операции выбранного пути записываются в JSON.
3. `heap-mapper` строит модель памяти и подбирает входные данные.
4. На основе модели генерируется C harness.
5. Harness компилируется совместно с анализируемой целевой функцией.
6. Результат запуска проверяется с помощью AddressSanitizer и
   UndefinedBehaviorSanitizer.

Ручной JSON остаётся основным входом для произвольного нормализованного пути.
`analyze-source` автоматически проводит поддерживаемое ограниченное подмножество
C и C++17 через существующий source pipeline.

## Формат входных данных

JSON содержит описание структуры, имя входного указателя, имя целевой функции
и последовательность операций пути:

```json
{
  "structure": {
    "name": "Node",
    "fields": [
      {"name": "key", "type": "int"},
      {"name": "next", "type": "pointer", "target": "Node"}
    ]
  },
  "entry_pointer": "head",
  "target_function": "inspect_list",
  "path": [
    {"op": "constraint", "expr": "head != NULL"},
    {"op": "constraint", "expr": "head.key == 1"},
    {"op": "assign", "lhs": "second", "rhs": "head.next"},
    {"op": "constraint", "expr": "second.key == 2"}
  ]
}
```

Поддерживаются операции `constraint`, `assign`, `malloc`, `free` и `deref`, а
также поля типов `int` и `pointer`. Примеры JSON и целевых функций находятся
в каталоге `examples`.

## Подтверждение нарушения

Пример генерации и выполнения теста для разыменования нулевого указателя:

```bash
java -jar target/heap-mapper-1.0.0-all.jar \
  examples/null_dereference.json \
  --out generated/null_dereference.c \
  --target-source examples/targets/trigger_null_dereference.c \
  --run
```

Для результата `VIOLATION` проверка считается успешной, если санитайзер
обнаружил ожидаемый тип нарушения. Поэтому аварийное завершение программы в
этом случае подтверждает воспроизведение ошибки.

## Модульное тестирование

Модульные и интеграционные тесты написаны на Groovy и Spock:

```bash
mvn clean test
```

Запуск opt-in тестов с установленным Joern:

```bash
MAVEN_OPTS=-Djdk.lang.Process.launchMechanism=VFORK \
  mvn clean test \
  -Dheapmapper.joern.cli="$JOERN_CLI" \
  -DargLine=-Djdk.lang.Process.launchMechanism=VFORK
```

Опциональные интеграционные тесты исходного frontend требуют внешнюю установку
Joern `v4.0.662`. Воспроизводимая установка, команды проверки и исследование
автоматического выбора операций описаны в
[`docs/joern-operation-discovery.md`](docs/joern-operation-discovery.md).
Source API умеет получать versioned каталог уже поддержанных direct field-read
и direct standard-`free` целей. `JoernSourceSession` строит один временный CPG,
после чего независимо экспортирует каталог, method-wide operation flow и один
schema-v1 `CpgSlice` на каждую цель:

```java
try (var session = frontend.openSession(List.of(sourceA, sourceB))) {
    var catalog = session.discover();
    var targets = catalog.candidates().stream().map(candidate -> candidate.target()).toList();
    var slices = session.analyzeAll(targets);
    var generated = new SourceTargetBatchOrchestrator().process(slices);
}
```

`SourceTargetBatchOrchestrator` независимо проводит каждый успешно
экспортированный slice через извлечение структуры и пути, структурное разрешение
входного указателя, трансляцию и `GeneratedTestDataGenerator`. Результат каждой
цели имеет статус `GENERATED`, `UNSAT`, `UNSUPPORTED` или
`TECHNICAL_FAILURE`, последнюю успешную стадию, частичные артефакты, длительность
downstream-обработки и размер построенной кучи. Время Joern export остаётся в
`JoernSessionMetrics`. Ошибка одной цели не останавливает остальные.
Входной указатель связывается с parameter declaration через
`CpgNode.Symbol.declarationId`; порядок параметров и совпадение имён не
используются как эвристика. Несколько pointer parameters допустимы, когда они
имеют общий root type и выбранный path структурно зависит ровно от одного из них.

`SourceTargetExecutionOrchestrator` опционально передаёт только успешно
подготовленные результаты в `ExecutableStage`, сохраняя порядок и изоляцию
целей. Команда `analyze-source` выбирает все поддерживаемые discovery-кандидаты;
политика выбора одного analyzer scenario остаётся задачей отдельного слоя.

Старые `SourceAnalysisRequest`, `OperationCatalogRequest` и
`OperationFlowRequest` сохранены; каждый такой запрос открывает короткоживущую
single-source session. Session переиспользует файл CPG, но каждый export всё ещё
запускает отдельный процесс Joern и заново загружает граф. Multi-file input
ограничен файлами с уникальными basenames; используемые локальные headers нужно
явно включать в source set.

## Экспериментальная оценка работы прототипа

Тестовые наборы расположены в каталоге `benchmarks`. Запуск полной выборки:

```bash
java -cp target/heap-mapper-1.0.0-all.jar \
  heapmapper.experiment.BenchmarkRunner \
  benchmarks/all-v1/manifest.json \
  --out reports/all-v1
```

Результаты сохраняются в каталоге `reports/all-v1`.

## Ограничения

- автоматический source pipeline ограничен поддерживаемым intraprocedural
  acyclic C/C++17 subset и не заменяет полный анализ C/C++;
- произвольная трасса статического анализатора по-прежнему переносится в JSON
  вручную;
- не поддерживаются арифметика указателей, приведения типов и `union`;
- отсутствует межпроцедурный анализ;
- один входной документ описывает одну самоссылочную структуру;
- legacy JSON-режим ожидает отдельный C target, а его сигнатура должна
  соответствовать описанию в JSON;
- C++17 source execution ограничен eligibility-контрактом выше и не реализует
  общую семантику C++ lifetime, constructors/destructors или containers.
