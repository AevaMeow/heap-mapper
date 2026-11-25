# Исследование автоматического выбора операций в Joern

## Статус

Исследование выполнено для Joern `v4.0.662`. На исследовательском этапе
production-код и schema-version 1 `CpgSlice` не изменялись; реализованный затем
ограниченный каталог описан ниже и также не меняет `CpgSlice`.

Цель исследования: определить, как получить из CPG каталог потенциальных
целевых операций, а затем построить отдельный target-relative `CpgSlice` для
каждой выбранной операции. Каталог операций не является доказательством ошибки:
он только заменяет ручной поиск координат цели. Выбор операции по предупреждению
SAST или по проектной политике остаётся отдельным этапом.

## Воспроизводимое окружение

Использовался официальный архив:

```text
https://github.com/joernio/joern/releases/download/v4.0.662/joern-cli-linux-x86_64.zip
```

Ожидаемая SHA-256:

```text
fa86ee74ce8ceaa5780732328966afc5e7771048e68a276caac7843e694e9499
```

Пример установки вне репозитория:

```bash
curl -L \
  https://github.com/joernio/joern/releases/download/v4.0.662/joern-cli-linux-x86_64.zip \
  -o /tmp/joern-cli-linux-x86_64.zip
sha256sum /tmp/joern-cli-linux-x86_64.zip
unzip /tmp/joern-cli-linux-x86_64.zip -d /tmp/joern-v4.0.662
```

`joern --version` в этой версии не поддерживается. Версию показывают banner
интерактивного `joern` и `joern-scan --help`.

Real-Joern тесты проекта включаются явно:

```bash
mvn \
  -Dtest=heapmapper.frontend.JoernIntegrationSpec \
  -Dheapmapper.joern.cli=/tmp/joern-v4.0.662/joern-cli \
  test
```

Для проверенного архива исходные 7 тестов прошли. После добавления каталога
real-Joern suite содержит 8 тестов.

## Один CPG для нескольких целей

CPG для всего набора примеров был построен один раз:

```bash
/tmp/joern-v4.0.662/joern-cli/joern-parse \
  examples/source \
  --output /tmp/heap-mapper-examples-v4.0.662.bin \
  --language c
```

После этого один и тот же файл CPG был прочитан несколькими Joern scripts.
`JoernSourceSession` теперь оформляет этот lifecycle в production API и строит
отдельные slice для
`inspect_artifact`:

- `root != NULL` на `artifact.c:9:9`;
- `root->payload` на `artifact.c:10:16`.

Первый результат содержал один `TARGET`, второй - предшествующий `CONTROL`,
`TARGET` и CFG/CONTROL edges. Идентификаторы метода, параметра и общей операции
совпали между результатами. Это подтверждает, что технически один загруженный
CPG можно использовать для нескольких target-relative запросов.

Session запускает `joern-parse` один раз, хранит временный `cpg.bin`, выполняет
discovery/operation-flow/target exports последовательно и удаляет весь workspace
при `close()`. Это reuse сохранённого файла CPG, а не reuse уже загруженного
графа: каждый export остаётся отдельным процессом Joern и включает повторную
загрузку CPG. Старые методы `JoernSourceFrontend` сохранены как короткоживущие
single-request sessions.

`openSession(List<Path>)` копирует явно переданный набор в плоский изолированный
input-каталог, поскольку Joern `v4.0.662` не импортировал вложенные translation
units в проверенном directory input. Поэтому basenames должны быть уникальны, а
локальные headers необходимо явно включать в набор. Исходные SHA-256 проверяются
до и после parse и перед/после каждого export; изменение делает session stale.

### Ограничение объединённого CPG

В каталоге `examples/source` несколько файлов независимо объявляют typedef
`Cell`. Joern присвоил объявлениям в `uaf_cell.c` имена `Cell<duplicate>7` и
`Cell<duplicate>8`, оставив alias `Cell`. Текущий `resolveDeclaration` считает
эти два объявления неоднозначными. Поэтому экспорт целей `uaf_cell.c` из
объединённого CPG завершился сообщением:

```text
ambiguous type alias for 'Cell'
```

Это ограничение текущего exporter, а не запрет Joern на повторное использование
CPG. До реализации project-wide CPG cache необходимо либо анализировать один
translation unit, как сейчас, либо усилить разрешение C typedef с учётом пары
struct/typedef и duplicate full names. Нельзя молча выбирать первое совпадение.

## Каталог операций через CPGQL

Экспериментальный CPGQL script перечислял следующие категории:

| Категория | CPG-признак |
| --- | --- |
| `ALLOCATION` | top-level assignment, RHS - direct `malloc` или `calloc` |
| `DEALLOCATION` | direct call с именем `free` |
| `FIELD_ACCESS` | `<operator>.fieldAccess` или `<operator>.indirectFieldAccess` |
| `POINTER_ASSIGNMENT` | `<operator>.assignment`, LHS identifier имеет pointer type |
| `LINK_WRITE` | assignment, LHS является field access |
| `RETURN` | `RETURN` node метода |

Для каждого кандидата были выгружены:

- CPG node ID, label, code и call name;
- function name/full name;
- file, line и column;
- идентификаторы используемых symbols;
- входящие `REACHING_DEF` nodes;
- непосредственные CFG predecessors/successors;
- управляющие predicates по CDG.

На текущих семи C-файлах найдено 34 кандидата:

| Категория | Количество |
| --- | ---: |
| `ALLOCATION` | 1 |
| `DEALLOCATION` | 1 |
| `FIELD_ACCESS` | 14 |
| `POINTER_ASSIGNMENT` | 2 |
| `LINK_WRITE` | 1 |
| `RETURN` | 15 |

Примеры обнаруженных операций:

- `second = malloc(sizeof(Cell))`, `runtime_alloc_cell.c:14:10`;
- `head->next = head`, `runtime_store_cell.c:13:5`;
- `second = head->next`, `uaf_cell.c:14:10`;
- `free(second)`, `uaf_cell.c:22:5`;
- `second->value`, `uaf_cell.c:24:18`.

Вложенный field access на левой стороне `LINK_WRITE` также является отдельным
CPG node. Потребителю каталога нужна явная политика: либо показывать обе
операции, либо подавлять дочерний `FIELD_ACCESS`, когда выбирается внешний
`LINK_WRITE`. Аналогично allocation лучше представлять внешним assignment, а не
отдельными assignment и `malloc` call.

Текущий exporter принимает target только среди `Call` nodes. Поэтому найденные
`RETURN` nodes нельзя передать в него без отдельного расширения exporter и
downstream contract. Наличие категории в discovery не означает её поддержку
существующим конвейером.

## Стабильность идентификаторов

Два запуска discovery на одном CPG и запуск на заново построенном CPG дали
побайтово одинаковый JSON:

```text
bfab94a6cb97fdd083a8d98f645ebd473346fd9d38016e5d60e2204e9c350203
```

Это только эмпирический результат для одинаковых sources, Joern version и
parse options. Числовой CPG node ID нельзя использовать как долговременный
внешний идентификатор. Для сохранённого target следует хранить как минимум
versioned source identity, function, operation kind, file, line, column и code;
node ID допустим только внутри жизненного цикла конкретного CPG. При повторном
поиске требуется проверка единственности кандидата.

## Сравнение механизмов Joern

### CPGQL

CPGQL является рекомендуемым механизмом discovery:

- позволяет точно классифицировать AST/CPG operations;
- предоставляет CFG, CDG, `REACHING_DEF`, `REF` и source metadata в одном
  запросе;
- позволяет определить собственный стабильный JSON contract;
- работает на уже построенном CPG и подходит для нескольких targets.

Минус: правила классификации являются кодом heap-mapper и должны быть
проверены fixtures/tests. Особенно важны вложенные calls, typedef, macros,
несколько operations на одной строке и C++ overloads.

### QueryDB и `joern-scan`

QueryDB ориентирована на именованные security queries, которые возвращают
находки с metadata/evidence. Это хороший источник targets, когда имеется
подходящий query bundle или когда target уже является SAST warning.

Официальный CLI archive `v4.0.662` не содержал установленных queries:

```bash
joern-scan --list-query-names
joern-scan --dump-to /tmp/querydb-v4.0.662.json
```

Список имён был пуст, dump содержал `[]`. Установка или разработка QueryDB
bundle является отдельной зависимостью. QueryDB не следует использовать как
универсальный каталог всех allocations, field accesses, assignments и returns:
для этого пришлось бы написать тот же набор правил в форме scanner queries.

### `joern-slice data-flow`

Стандартный data-flow slicer строит обратный interprocedural DDG slice от call
arguments. JSON содержит `SliceNode` и только `REACHING_DEF` edges. В локальном
эксперименте он связал `head`, `second`, `head->next` и `second->value`, но:

- не содержит CFG, CDG, branch polarity и type declarations;
- не различает target/runtime operation phases;
- не моделирует `free` как lifetime event;
- sink filter по одинаковому code собрал nodes из `inspect` и `inspect_chain`;
- не является готовым schema-v1 `CpgSlice`.

В `v4.0.662` переданные общие `--file-filter` и `--method-name-filter` не
ограничили локальный результат на объединённом CPG, хотя `--sink-filter`
сработал. Поэтому на эту комбинацию нельзя полагаться без version-pinned
regression test и проверки output.

### `joern-slice usages`

Usage slice группирует parameters/locals и наблюдаемые calls. Для `second` он
показал assignment, null check, field accesses и `free`, что полезно для
предварительного поиска lifetime-related variables. Однако результат:

- variable-centric, а не target-relative;
- не содержит CFG path, branch polarity или control dependencies;
- не задаёт строгий порядок операций пути;
- не различает field read/write с нужной heap-mapper семантикой;
- не конвертируется напрямую в существующий `CpgSlice`.

В локальном `v4.0.662` общие file/method filters также не сузили usage output.

## Рекомендуемая архитектура

Рекомендуемый поток не меняет существующий формат slice:

```text
source set + Joern version/options
-> temporary session CPG
-> CPGQL operation discovery
-> operation catalog
-> SAST warning or explicit target-selection policy
-> existing exporter once per selected target
-> one schema-v1 CpgSlice per target
-> existing extractor / translator / generator / execution stages
```

Практические правила:

1. Пиновать Joern version и checksum.
2. В текущем increment не сохранять CPG между sessions; source digest защищает
   только lifetime открытой session.
3. Выполнять discovery и target export на одном CPG.
4. Использовать source tuple как внешнюю identity, а node ID - как внутреннюю.
5. Не объединять несколько targets в один `CpgSlice`.
6. Не считать все обнаруженные operations предупреждениями безопасности.
7. Перед project-wide cache исправить и протестировать разрешение повторных C
   typedef в объединённом CPG.
8. Сохранять текущие typed `UNSUPPORTED` outcomes для обнаруженных, но ещё не
   переводимых операций.
9. Измерять build CPG отдельно от каждого export; export time включает запуск
   процесса Joern и загрузку сохранённого CPG.

Первый безопасный implementation increment: отдельный Joern script и
frontend-neutral `OperationCandidate` catalog для direct field accesses и
direct `free`, поскольку эти target kinds уже поддержаны downstream. Allocation,
link write и return следует открывать только вместе с соответствующей
поддержкой exporter/translator/execution contracts.

## Реализованный ограниченный каталог

Первый increment реализован без изменения `CpgSlice`:

- `OperationCatalogFrontend` задаёт отдельную discovery boundary;
- `OperationCatalogRequest` принимает один нормализованный путь к C source;
- `OperationCandidateCatalog` имеет независимую schema version 1;
- `OperationCandidate.FieldRead` и `OperationCandidate.Free` являются
  типизированными вариантами;
- `JoernSourceFrontend.discover` запускает отдельный
  `discover-operation-candidates.sc` и импортирует его JSON;
- выбранный `candidate.target()` передаётся в обычный `SourceAnalysisRequest`,
  поэтому каждый следующий `CpgSlice` по-прежнему содержит ровно один target.

Пример программного потока:

```java
var catalog = frontend.discover(new OperationCatalogRequest(source));
var candidate = catalog.candidates().getFirst();
var result = frontend.analyze(new SourceAnalysisRequest(source, candidate.target()));
```

Каталог содержит только точные координаты с обязательной колонкой и не хранит
Joern node ID. Он сортируется детерминированно и отклоняет два кандидата с одним
`TargetPoint`, поскольку существующий exporter не сможет однозначно выбрать
между ними.

Field-read discovery допускает только одноуровневый
`<operator>.indirectFieldAccess` с identifier base. Исключаются:

- левая сторона простого и compound assignment;
- pre/post increment и decrement;
- address-of и `sizeof`;
- вложенные, cast, array и другие сложные bases;
- операции без точных line/column metadata.
- операции из включённых headers и CFG-недостижимый код.

Free discovery допускает только `free(identifier)` с `methodFullName == free`,
разрешённым parameter/local symbol и отсутствующим внутренним методом с тем же
full name. Последняя проверка исключает пользовательскую функцию `free`, даже
когда Joern одновременно сохраняет внешний callee stub.

Real-Joern regression для `uaf_cell.c` обнаруживает три field reads на строках
14, 19 и 24 и один standard free на строке 22. Для
`runtime_store_cell.c` запись `head->next = head` исключается, а чтение
`head->value` сохраняется. Обнаруженный free успешно создаёт отдельный
target-relative slice. Fixture с пользовательской функцией `free` даёт пустой
каталог. Дополнительный fixture исключает field/free из вложенного `sizeof`,
операции после `return` и field read из локального header, но сохраняет и
успешно экспортирует field-read/standard-`free` цели через parameter с именем
`NOT_NULL`. После `#undef NULL` обычный parameter с точным именем `NULL` также
отличается от Joern synthetic macro node `<unknown> NULL` и проходит оба вида
целей.

`JoernSourceSession` повторно использует один CPG для discovery, operation flow и
любого числа target-relative exports. `analyzeAll` детерминированно сортирует и
дедуплицирует `TargetPoint`, продолжает после ошибки отдельной цели и сохраняет
по одному `Success`/`Failure` на уникальную цель. Формат `CpgSlice` не изменён.
`JoernSessionMetrics` разделяет время `joern-parse` и каждого export. Постоянного
cache нет; CPG и JSON/log artifacts удаляются при `close()`.

Итоговая проверка с pinned Joern выполнила все 196 Maven tests без ошибок и
пропусков, включая 8 real-Joern integration tests.

## Официальные источники

- [Joern v4.0.662 release](https://github.com/joernio/joern/releases/tag/v4.0.662)
- [CPG slicing](https://docs.joern.io/cpg-slicing/)
- [Joern Scan](https://docs.joern.io/scan/)
- [QueryDB README](https://github.com/joernio/joern/blob/v4.0.662/querydb/README.md)
- [JoernSlice.scala](https://github.com/joernio/joern/blob/v4.0.662/joern-cli/src/main/scala/io/joern/joerncli/JoernSlice.scala)
- [DataFlowSlicing.scala](https://github.com/joernio/joern/blob/v4.0.662/dataflowengineoss/src/main/scala/io/joern/dataflowengineoss/slicing/DataFlowSlicing.scala)
- [UsageSlicing.scala](https://github.com/joernio/joern/blob/v4.0.662/dataflowengineoss/src/main/scala/io/joern/dataflowengineoss/slicing/UsageSlicing.scala)
