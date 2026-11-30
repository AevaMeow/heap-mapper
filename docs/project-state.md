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

### Анализ исходного C-кода

```text
C source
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

### CLI анализа исходника

`analyze-source <file.c>` подключает source pipeline к пользовательскому CLI.
Команда открывает одну `JoernSourceSession`, выполняет discovery, дедуплицирует
цели с сохранением порядка каталога, экспортирует slices и запускает batch
preparation. Опция `--execute` дополнительно включает
`SourceTargetExecutionOrchestrator`. Путь к Joern задаётся через
`--joern-cli <directory>` или `-Dheapmapper.joern.cli=<directory>`.

В `stdout` выдаётся ровно один компактный JSON-документ с локальными статусами
всех целей и timings; ошибки аргументов и запуска команды идут в `stderr`.
Локальная ошибка export, preparation или execution не удаляет запись цели и не
прерывает последующие цели. Legacy CLI с позиционным JSON-файлом сохранён.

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

Поддержаны field-read и direct-`free` targets. Runtime field stores, runtime
allocation, root reassignment и alias refinements, которые backend не может
безопасно восстановить, возвращаются как typed unsupported outcomes. Lifetime
operations пути не применяются к initial heap заранее.

## Проверенные результаты

- Real-Joern CLI integration на `examples/source/uaf_cell.c` проверяет режимы
  generation-only и generation-with-execution, JSON-only `stdout`, пустой
  `stderr` успешного запуска, порядок целей `[14, 19, 22, 24]`, отсутствие
  дубликатов и локальную изоляцию неподдерживаемых/ошибочных целей.
- Полный Maven suite: 260/260, без failures, errors и skips.
- Real-Joern integration: 14/14 на Joern `v4.0.662`, включая CLI-сценарий.
- Focused `ExecutableStageSpec`: 26/26.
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
- Path export поддерживает только bounded intraprocedural acyclic C subset,
  one-level fields и ограниченный набор expressions/lifetime calls.
- Generated heap ограничен одним entry root и одним recursive structure type.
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
- Реализация генерирует C11. Полная source-to-execution поддержка C++ пока
  отсутствует.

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
2. Реализовать обязательный bounded C++ frontend: выбор языка, `new`/`delete`,
   корректное построение C++ objects и отдельные end-to-end tests без попытки
   поддержать полную семантику C++.
3. Исследовать duplicate reachability marker и определить единственного
   владельца marker semantics до финальной стабилизации runtime oracle.
4. Добавить analyzer warning/trace input как отдельный этап.
5. Обновить canonical benchmark reports только отдельной воспроизводимой задачей.
