# heap-mapper: состояние проекта

## Назначение

Исследовательский прототип генерирует тестовые данные для динамических структур
данных в программах на C/C++. Проект сфокусирован на восстановлении кучи для
одного выбранного пути, а не на полном символьном исполнении или моделировании
всей семантики C/C++.

Текущий стек: Java 21, Maven, Groovy/Spock, Clang/AddressSanitizer и Joern
`v4.0.662`.

## Реализованные конвейеры

### Нормализованный путь

```text
JSON path
-> PathParser
-> AddressMapper
-> MappingResult
-> C11 harness
-> optional target execution
-> sanitizer classification
```

DSL пути поддерживает `constraint`, `assign`, `malloc`, `free` и `deref`.
`AddressMapper` моделирует псевдоадресную кучу, aliases, pointer disequality и
состояния lifetime `allocated`/`freed`. Результаты mapper: `SAFE` и
`VIOLATION`; несовместимые ограничения образуют infeasible path.

### Анализ исходного C/C++-кода

```text
C/C++ source
-> Joern / CPG
-> schema-v1 CpgSlice
-> CpgStructureExtractor
-> CpgPathExtractor
-> EntryPointerSymbolResolver
-> CpgToPathTranslator
-> GeneratedTestDataGenerator
-> GeneratedTestData
```

`JoernSourceSession` строит один временный CPG для явно переданного набора
исходников и независимо экспортирует discovery catalog, operation-flow graph и
target-relative slices. `analyzeAll` сортирует и дедуплицирует цели, сохраняет
отдельный результат каждой цели и продолжает работу после ошибки одного export.

`SourceTargetBatchOrchestrator` независимо проводит каждый успешный slice через
извлечение структуры и пути, разрешение входного указателя, трансляцию и
генерацию concrete input. `SourceTargetBatchResult` различает `GENERATED`,
`UNSAT`, `UNSUPPORTED` и `TECHNICAL_FAILURE`, хранит последнюю успешную и
ошибочную стадии, partial artifacts, диагностику, downstream-время и размер
построенной кучи.

`SourceTargetExecutionOrchestrator` отдельно запускает `ExecutableStage` только
для `GENERATED` результатов, сохраняет порядок целей и изолирует compile/runtime
ошибки одной цели от остальных. Результат раздельно фиксирует compilation, run,
target reach, sanitizer и diagnostic-correlation observations; достижение
маркера не объявляется доказательством всего выбранного пути. Ошибки построения
`ExecutableTestRequest` также остаются локальными для цели и не прерывают batch.

`ExecutableStage` реализован отдельно. Он проверяет строгий контракт между
`CpgSlice` и `GeneratedTestData`, находит field-read или direct standard-`free`
target через Clang JSON AST, временно инструментирует исходник, компилирует его
с sanitizer и сопоставляет ASan report с выбранной исходной операцией. Для уже
структурно разрешённого standard `free` допускается точное Joern-представление
результата `unresolved:ANY`; произвольные вызовы и другие разрешённые типы не
ослаблены. Для free-target Clang строит один полный AST, связывает конкретный
`CallExpr.referencedDecl.id` с `FunctionDecl` в том же документе и проверяет всё
его redeclaration-семейство. Пользовательское определение с телом отклоняется;
неразрешённая связь или неизвестный library-header provenance также дают
`UNSUPPORTED`. Одноимённая несвязанная функция не влияет на стандартный вызов.

Для eligibility-approved C++17 target stage создаёт все входные объекты через
`new T{}` до заполнения полей, затем устанавливает scalar values, raw-pointer
links, `nullptr` и циклические связи. После обычного возврата target каждый
harness-owned объект удаляется ровно один раз. C11-ветка остаётся на
`malloc`/`NULL`. C++ target `free` явно отклоняется, чтобы не смешивать
`new`/`delete` с C allocation lifetime.

### CLI анализа исходника

`analyze-source <source.c|source.cc|source.cpp|source.cxx>` подключает source
pipeline к пользовательскому CLI.
Команда открывает одну `JoernSourceSession`, выполняет discovery, дедуплицирует
цели с сохранением порядка каталога, экспортирует slices и запускает batch
preparation. Опция `--execute` дополнительно включает
`SourceTargetExecutionOrchestrator`. Путь к Joern задаётся через
`--joern-cli <directory>` или `-Dheapmapper.joern.cli=<directory>`.

В `stdout` выдаётся ровно один компактный JSON-документ с локальными статусами
всех целей и timings; ошибки аргументов и запуска команды идут в `stderr`.
Локальная ошибка export, preparation или execution не удаляет запись цели и не
прерывает последующие цели. Legacy CLI с позиционным JSON-файлом сохранён.

`--output-dir` сохраняет `report.json`. Совместно с `--execute` он также
публикует пакет контрольного входа сразу после подготовки harness, до компиляции:
`ControlArtifactExport` записывает начальную кучу из `GeneratedTestData`, исходник,
инструментированную копию, harness, контрольные суммы и аргументы сборки.
При формировании входа не используются terminal metadata и `MappingResult`.
`ControlArtifactExport.recordPreparation` сохраняет проверенный начальный граф
контрольного пути чтения или одиночного завершающего `free` до передачи пакета исполнителю, в том числе без
`--execute`. Отчёт различает `GRAPH_ONLY`, `SAVED`, `FAILED` и `NOT_EXPORTED`;
`harness_preparation` отделён от записи harness и от исхода компиляции.
Перенос и сборка полных пакетов проверяются `SourceReportSpec` для безопасных
C11/C++17 примеров. Зависимости вне единицы трансляции не сохраняются.

С `--output-dir` в отчёт также входит SHA-256 представления сформированного
начального графа, включая цели без опубликованного `test-data.json`. При
подготовленном контрольном графе исходник и инструментированная копия сохраняются до компиляции. Настоящий
отказ линковки проверяет `SourceReportSpec` на `control_link_error.cpp`:
`GENERATED` → граф записан → `PREPARED` → пакет `SAVED` → `COMPILE_ERROR`, запуск не начат.
В `metadata.json` остаются четыре исходные контрольные суммы. Обновления
статусов сборки и запуска публикуются атомарной заменой файла.

При ошибке записи полного пакета сборка цели не начинается, рабочий каталог
сохраняется и предпринимается попытка создать резервную копию. Первичная публикация
остаётся `FAILED`. `SourceReportSpec` проверяет реальный отказ записи (коллизия
с символической ссылкой), хеши перенесённой резервной копии и нативный C++17-запуск.

Контроль раннего экспорта `free_linked.c` проверяет физический `test-data.json`
с двумя связанными объектами. Runtime `FIELD_WRITE` транслируется в `Assign`, а
`GeneratedTestDataBuilder.validateSupportedPath` принимает runtime field store.
Такой путь выходит из read-only подмножества контроля (`NON_READ_ONLY_PATH`),
поэтому `test-data.json` для него отсутствует из-за `OUTSIDE_CONTROL_SUBSET`,
а не из-за сериализации.

### Этап 2C: повторное наблюдение

`replay <package> --output-dir <new-directory>` в отдельной JVM читает только
локальный пакет 2B.3. `ReplayPackage` проверяет язык/стандарт, четыре фиксированных
имени и хеша, JSON и формат маркера. `ReplayCommand` раздельно фиксирует загрузку,
целостность, подготовку, версию компилятора, сборку и исполнение. `NativeTools`
переиспользуется исходным исполнителем и replay: флаги Clang, ограниченный процесс,
точное сопоставление маркера и распознавание сообщений ASan. Сопоставление диагностики
с прогнозом mapper для replay не производится. Нет сессии Joern, повторной генерации
или изменения metadata. Возвращаются `replay-report.json` и четыре stream-лога,
включая отрицательные наблюдения. Интерфейс, статусы и требования — в README.

Применимость: доверенные контрольные пакеты C11/C++17 с доступной системной
toolchain. Структурную допустимость графа и прохождение всего пути этот запуск
не устанавливает. Для UnitTestBot/KLEE нужны отдельные нативные адаптеры;
объединять следует наблюдения, а не форматы тестовых входов.

### Этап 3: проверка области входов

Сохранённые входы независимо проверяет CLI `validate-graph`, см.
[область входов](experiment-input-domain.md). Общая проверка охватывает
типизированные значения и идентичность ссылок; границы размера и формы
задаются отдельным профилем. Сопоставление JSON с нативным аргументом
остаётся отдельным экспериментальным наблюдением.

### Этап 4: адаптация результатов пилота

`tools/pilot_adapters/adapt.py` восстанавливает достижимый входной граф для
четырёх закреплённых контролей. В повторном пилоте получено 42 KTest и 15
GoogleTest: 42 и 8 полных графов соответственно прошли общий профиль; для 7
GoogleTest объект числового указателя не установлен. `observe.py` независимо
подтвердил предвызовный снимок для 36 запущенных KTest; для GoogleTest такое
соответствие не измерялось. См. [контракты, команды и архив результатов](experiment-adapters.md).

### Этап 5: внешний пилот и протокол оценки

Этап 5 подготовил [предварительную выборку](experiment-selection.md),
[манифест](experiment-selection.json) и [протокол](experiment-protocol.md).
Пять внешних пилотных и четыре резервных кандидата C11 проверены по исходникам
коммита `testcomp26^{}`. Независимый C++17-кандидат при ограниченном просмотре
Juliet 1.3 не подтверждён. Генераторы на новых назначениях не запускались.
До заморозки основного набора нужны привязка адаптеров к новым схемам, проверка
особых условий формы/владения, наблюдение аргумента и измерение decision edges.

### Расширение модели памяти (этапы 1–6)

Реализовано и зафиксировано в истории (`ee2b305`, `a3f8890`, `65ea7f9`,
`000702a`, `2a13c0b`, `54d8c42`):

- типизированные `MemoryObject` и четыре состояния `PointerValue` (`KnownPtr`,
  `NullPtr`, `UnknownPtr`, `UninitializedPtr`);
- операция `Declare` и последовательные присваивания указательным переменным;
  достижимым считается последнее определение перед использованием;
- равенство указателей через слияние предварительно выбранных адресов
  (`I05-equality-conflict` классифицируется как SAFE);
- отдельное хранение первоначальной входной структуры `inputStructure()`:
  операции времени выполнения меняют только текущее состояние `objects()`;
- трансляция из CPG объявлений локальных указателей, последовательных
  присваиваний, нулевой константы в указательном контексте и записей в поля
  (`FIELD_WRITE`);
- записи в указательные и скалярные поля во время выполнения: генератор строит
  вход по первоначальной структуре, воспроизведение применяет записи поверх
  сформированных объектов.

Доступно только на уровне внутреннего представления:

- `AddressMapper.processPath(operations, phases)`: семантика записи зависит от
  фазы операции; вызов без фаз сохраняет прежнюю семантику ограничений;
- `ReachabilityAnalyzer`: достижимость объектов от явно заданных корней,
  результаты `Conclusive` и `Inconclusive`, сравнение двух снимков; компонент
  пока не используется генератором и CLI.

Частично реализовано:

- записи в поля поддерживаются для доступа одного уровня и линейных путей;
- копирование скалярного поля требует известного значения источника;
- условие по записанному скалярному полю поддерживает только равенство.

На коммите `54d8c42` полное рабочее дерево проходило 749 тестов с Joern
`v4.0.662` без ошибок и пропусков; `benchmarks/all-v1` — 94/94
(SAFE 38, UNSAT 13, VIOLATION 13, UNSUPPORTED 30).

### C++17 eligibility

Перед экспортом target slice C++ translation unit один раз проверяется Clang
JSON AST validator и кэшируется на время session. Допускается глобальная
неперегруженная `void target(T *)`, где `T` — complete aggregate, trivial,
trivially destructible, standard-layout `struct` с публичными non-static `int`
и raw self-pointer fields. Target и complete root record должны быть прямыми
source-local declarations; `extern "C"` wrapper и определение root только в
header в MVP не поддерживаются. `nullptr` нормализуется в существующий
schema-v1 `NullLiteral`; версия и структура контракта не меняются.

Classes, inheritance, user constructors/destructors, methods, non-public,
static и bit fields, default initializers, references, smart pointers,
namespaces, templates, overloads, variadics, `new`, `delete`, C `free` и target
object construction дают target-local `UNSUPPORTED` с устойчивым reason code.
Это semantic rejection, а не technical frontend failure; другие batch targets
продолжают обрабатываться независимо. Аварийный exit Clang классифицируется как
technical failure, а не как неподдерживаемая C++-конструкция.

## Версионированные контракты

- `CpgSlice` schema 1: structured expressions, symbols, type identities,
  DATA/CONTROL/CFG edges, branch polarity и source provenance.
- `OperationCandidateCatalog` schema 1: exact source targets для поддерживаемых
  direct one-level field reads и direct external standard `free(symbol)`.
- `OperationFlowGraph` schema 1: method-wide pointer declarations, reaching
  definitions, aliases, unsupported operations и compressed CFG topology.

Схемы независимы. Numeric CPG IDs являются import-local identities; устойчивой
provenance-опорой служит source location. Поле CPG `code` используется только
как диагностический текст, но не как источник семантики.

## Извлечение пути

`CpgPathExtractor` работает с bounded intraprocedural acyclic subset:

1. Разрешает exact `TargetPoint` и предпочитает импортированный target node ID.
2. Ограничивает граф CFG-предками цели и отклоняет циклы.
3. Требует единственный operation-level CFG path.
4. Выводит branch polarity из выбранного CFG successor и сверяет её с CONTROL.
5. Поднимает `REACHING_DEF` до DATA dependencies.
6. Сохраняет predicates, assignments, field reads/writes, calls, allocation,
   deallocation и target как untranslated path events.

Exporter сжимает CFG через промежуточные expression nodes. Source order не
используется для восстановления execution order. Неоднозначные reconverging
paths, loops и interprocedural producers отклоняются типизированно.

## Входной указатель и структура

`EntryPointerSymbolResolver` связывает method parameter declaration с точным
символом выбранного пути через `declarationId`. Имена и порядок параметров не
используются как эвристика. Несколько pointer parameters допустимы, если они
имеют общий recursive root type, а путь зависит ровно от одного parameter
origin. Multiple origins, разные root types, неподдерживаемая глубина и
неоднозначные symbol identities сообщаются явно.

`CpgStructureExtractor` поддерживает один recursive struct с plain `int` fields
и произвольным числом self-referential pointer fields. Он извлекает только type
model; object count, links, NULL, aliases и cycles определяются выбранным путём.

## Поиск операций и последовательностей

Joern discovery экспортирует только exact CFG-reachable one-level field reads и
direct standard `free(identifier)`. Field writes, unevaluated expressions,
complex bases/arguments, wrapper frees и user-defined `free` не выдаются как
поддерживаемые цели.

`DynamicObjectSequenceAnalyzer` анализирует method-wide operation flow и
классифицирует field-read-after-free, double-free и read-before-free control как
`CONFIRMED`, `POTENTIAL`, `UNDETERMINED` или `UNSUPPORTED`. CFG reachability
означает структурную возможность, а не predicate feasibility. Анализатор не
выбирает сценарий автоматически.

## Concrete input generation

`GeneratedTestDataGenerator` повторно запускает существующий backend и строит
immutable concrete heap только из root-reachable input objects. Object identity
стабильна (`object_1`, `object_2`, ...), все scalar и pointer fields полностью
инициализированы, а witness/default origin сохраняется в metadata.

Поддержаны field-read и direct-`free` targets. Runtime field stores (указательные
и скалярные) применяются к текущему состоянию объектов, а вход строится по
первоначальной структуре. Runtime allocation, root reassignment и alias
refinements, которые backend не может безопасно восстановить, возвращаются как
typed unsupported outcomes. Lifetime operations пути не применяются к initial
heap заранее.

## Проверенные результаты

Для основного сравнения выбраны внешние генераторы: UnitTestBot C/C++ и upstream KLEE
с явно ограниченной областью входов. Отдельный KLEEF рассматривается как сравнение
конфигураций родственного движка. Собственный Random Generator не разрабатывается
в качестве основного метода сравнения. Старый синтетический baseline относится к
другой постановке. Основания, команды, результаты пилота и требования к валидации —
в [исследовании инструментов](experiment-tool-selection.md).

- Real-Joern CLI integration на `examples/source/uaf_cell.c` проверяет режимы
  generation-only и generation-with-execution, JSON-only `stdout`, пустой
  `stderr` успешного запуска, порядок целей `[14, 19, 22, 24]`, отсутствие
  дубликатов и локальную изоляцию неподдерживаемых/ошибочных целей.
- C++17 CLI integration на `cpp_nullptr.cpp` проходит discovery, schema-v1
  export, eligibility, generation, C++17 compilation, target reach и normal
  completion без ASan report. Generation-only pipeline проверен отдельно.
- Неподдерживаемый C++ target с user constructor возвращает
  `USER_CONSTRUCTOR_UNSUPPORTED`; execution имеет статус `SKIPPED`.
- Полный Maven suite с Joern `v4.0.662`: 314/314, failures 0, errors 0, skips 0.
- Real-Joern `JoernIntegrationSpec`: 14/14; CLI `MainSpec`: 15/15.
- Focused `ExecutableStageSpec`: 31/31.
- Focused batch/orchestrator spec: 17/17.
- Focused resolver/structure/orchestrator/session tests: 45/45.
- Real multi-target batch из одного CPG генерирует и исполняет независимые
  two-object inputs для target `free` и последующего UAF field read; обе цели
  достигаются, а UAF ASan report сопоставляется только со второй целью.
- Execution coverage включает SAFE field read, confirmed UAF, SAFE target free и
  confirmed double-free.
- Schema-v1 `CpgSlice`, `AddressMapper` и `GeneratedTestData` не изменялись при
  добавлении batch generation/execution и исправлении Joern-типа `free`.

Проверенная SHA-256 официального архива Joern `v4.0.662`:
`fa86ee74ce8ceaa5780732328966afc5e7771048e68a276caac7843e694e9499`.

## Ограничения

- `analyze-source` выбирает все поддерживаемые discovery-кандидаты; отдельной
  политики выбора одного analyzer scenario пока нет.
- Нет parser/model для SAST warning или analyzer trace и нет автоматической
  политики выбора scenario.
- Path export поддерживает только bounded intraprocedural acyclic C/C++17 subset,
  one-level fields и ограниченный набор expressions/lifetime calls.
- Generated heap ограничен одним entry root и одним recursive structure type.
- Достижимость объектов (`ReachabilityAnalyzer`) — характеристика абстрактного
  графа относительно явно заданных корней; потеря достижимости не является
  утверждением об утечке памяти реальной программы.
- `malloc` создаёт non-input objects, которые обычный harness не материализует.
- Operation-flow analysis не решает correlated predicates и не разворачивает
  loops; distinct definitions считаются potential aliases без disequality
  evidence.
- Multi-file Joern sessions требуют уникальные basenames и явную передачу local
  headers; повторные same-name typedefs могут быть неоднозначны для combined CPG.
- Original-source matching ограничен unambiguous field reads и single-line
  direct `free(symbol)`.
- Clang declaration linkage для free-target требует полный AST в пределах
  configured output limit и provenance абсолютного `stdlib.h`, `cstdlib` или
  `malloc.h`; ручная декларация `free` неизвестного происхождения отклоняется.
- Отсутствие ASan report само по себе не доказывает безопасность программы.
- Legacy normalized-JSON harness остаётся C11. C++17 source execution ограничен
  eligibility-approved aggregate/raw-pointer subset и не моделирует general C++
  lifetime, constructors/destructors, containers или ownership abstractions.
- C++ execution tests покрывают `nullptr` в pointer fields, но отдельного
  target-correlated ASan regression для null root пока нет.

## Архитектурные решения

- Не превращать heap-mapper в general symbolic execution engine.
- Разделять target discovery, method-wide operation flow и target-relative slice.
- Разделять initial-state constraints и runtime path effects.
- Не ослаблять unsupported semantics до приблизительных операций.
- Не считать CFG reachability доказательством path feasibility.
- Не описывать synthetic benchmark oracle как подтверждение исходной внешней
  программы.
- Переиспользовать существующий one-target pipeline для каждой batch-цели и
  изолировать ошибки целей.

## Дальнейший план

1. Добавить явную scenario selection policy поверх discovery/operation-flow,
   не смешивая её с batch generation и execution.
2. Исследовать duplicate reachability marker и определить единственного
   владельца marker semantics до финальной стабилизации runtime oracle.
3. Добавить analyzer warning/trace input как отдельный этап.
4. Обновить canonical benchmark reports только отдельной воспроизводимой задачей.
