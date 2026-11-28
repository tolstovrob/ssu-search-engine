# Поиск по Хабру

Учебный проект поисковой системы по русскоязычным техническим статьям. Этапы разработки описаны в [плане проекта](PROJECT_PLAN.md).

Для сборки на Linux нужны JDK 21 или новее и sbt. Команда проверки сборки — `sbt compile`.

## Модуль scraper

Снимок хранит очередь SQLite, оригинальные HTML, JSONL и манифест. Для пилота используем пять хабов и комбинацию исторических и свежих лент. Состав свежих лент меняется, поэтому повторяемость начинается с сохранённых HTML. Итоговые квоты из плана относятся к отдельному историческому корпусу 2022–2025.

На Linux выполните из корня репозитория. Контактный адрес используется в заголовке User-Agent в запросах к Хабру.

```bash
printf '%s' 'Контактный e-mail скрейпера: '
IFS= read -r HABR_CRAWLER_CONTACT
export HABR_CRAWLER_CONTACT
sbt 'scraper/run enqueue data/pilot configs/pilot-seeds.txt'
sbt 'scraper/run fetch data/pilot 1'
sbt 'scraper/run parse data/pilot'
hubs=$(paste -sd ' ' configs/pilot-hubs.txt)
sbt "scraper/run discover data/pilot 2022 2026 $hubs"
sbt 'scraper/run fetch data/pilot 53'
sbt 'scraper/run parse data/pilot'
```

- `enqueue` добавляет URL из файла по одному на строку. Пустые строки и строки с `#` пропускаются.
- `discover` сохраняет указанные ленты и добавляет статьи из выбранных лет по кругу между лентами. Если лента уже сохранена, разбирается локальная копия.
- `fetch` обрабатывает заданное число ожидающих URL. Повторный запуск продолжает очередь. Ответы 404/410/451 и запреты robots.txt остаются в журнале SQLite. На запрете доступа и признаках CAPTCHA сбор останавливается.
- `parse` работает локально. В `data/pilot/articles.jsonl` каждая строка содержит статью, отдельные блоки кода и упорядоченные абзацы. `rejected.jsonl` содержит причины исключения, а `manifest.json` фиксирует SHA-256, покрытие полей и распределение по годам и хабам. Наличие кода зависит от содержания статьи, пропущенные числовые метаданные сериализуются как `null`.

Поле `views` содержит значение `readingCount` из данных сохранённой страницы. В `views_display` попадает текст исходного счётчика просмотров, если он присутствует. Для комментариев сохраняется только числовой счётчик.

Проверить повторный офлайн-экспорт можно командами `sha256sum data/pilot/articles.jsonl`, `sbt 'scraper/run parse data/pilot'` и снова `sha256sum`. Тесты запускаются командой `sbt test`.

### Первый пилот · 28 ноября 2026

- Сохранены 54 страницы статей. В JSONL вошли 52 уникальные статьи, 5 524 фрагмента и 328 блоков кода. Две статьи исключены по порогу в 1 000 знаков основного текста.
- По годам получилось 4 / 6 / 5 / 8 / 29 статей за 2022–2026 соответственно. Покрытие исходных хабов: Java — 10, Python — 14, «Системное администрирование» — 10, «Администрирование баз данных» — 12, «Машинное обучение» — 15. Одна статья может входить в несколько хабов.
- Заголовки, даты и код сверены с исходным HTML всех принятых статей. Автор, хабы, теги, рейтинг, просмотры, закладки и число комментариев заполнены у 52 из 52 статей. Код есть в 28 статьях.
- Сбор продолжился после остановки процесса с сохранённой очередью. Два экспорта в отдельных сетевых пространствах имён без сети дали одинаковые JSONL и манифест. SHA-256 JSONL — `2b0e07af0aa0bf4253e5467c861e62fce277f3205754eaba7e9e7c809e053cd7`.

## Базовый поиск Lucene

```bash
sbt 'cli/run index data/pilot/articles.jsonl data/pilot/index-bm25'
sbt 'cli/run search data/pilot/index-bm25 утечки памяти java'
sbt 'cli/run explain data/pilot/index-bm25 1112048 утечки памяти java'
```

Команда индексации публикует готовое поколение в новом каталоге. Для повторной индексации задайте другой путь. Базовый режим использует BM25 и RussianAnalyzer, удваивает вклад заголовка и возвращает статьи со сниппетами и ссылками. Абзацы хранятся рядом с родителем и доступны для развития поиска по фрагментам.

## Базовый стенд оценки

В `configs/eval-queries.jsonl` собраны 100 проектных запросов, распределённых по пяти классам и двум выборкам (60 dev и 40 test). Это стартовый список для разметки. Размечайте каждую пару по шкале 0–2 и храните итог в JSONL с полями `query_id`, `article_id`, `grade`.

```bash
sbt 'evaluation/run run data/pilot/index-bm25 configs/eval-queries.jsonl runs/pilot-bm25.jsonl'
sbt 'evaluation/run pool runs/pilot-pool.jsonl runs/pilot-bm25.jsonl'
sbt 'evaluation/run score configs/eval-queries.jsonl runs/qrels.jsonl runs/pilot-bm25.jsonl'
```

Для общего пула передайте несколько прогонов. В пул входят первые десять результатов и каждый пятый результат из остальной выдачи до позиции 50. Пары перемешаны и не содержат исходных позиций. Отчёт показывает покрытие разметки. P@10, MRR@10 и nDCG@10 требуют оценок всех возвращённых документов в десятке. Recall@50 считается относительно известных по пулу релевантных статей. При отсутствии подходящих оценок метрика отображается как `null`.

## Локальный HTTP API

Запуск с готовым индексом.

```bash
sbt 'api/run data/pilot/index-bm25 8080'
curl -fsS http://127.0.0.1:8080/v1/health
curl -fsS http://127.0.0.1:8080/v1/search \
  -H 'Content-Type: application/json' \
  -d '{"query":"утечки памяти java","limit":5}'
```

Сервер держит индекс открытым на `127.0.0.1`. В поиске и фильтрации доступны хабы (`hubs`), даты публикации в UTC (`date_from`, `date_to`, включительно) и порог рейтинга (`min_rating`). `POST /v1/filter` с пустым запросом возвращает статьи от новых к старым. `POST /v1/explain` принимает запрос и ID статьи. `GET /v1/documents/{id}` выдаёт метаданные со списком фрагментов по 30 записей. `GET /v1/passages/{id}` выдаёт до 2 000 символов фрагмента. Оба GET-маршрута принимают `offset`.

Веб-поиск открывается по адресу `http://127.0.0.1:8080/`. При пустом запросе видны свежие статьи снимка. Поиск показывает подсветку, хабы, теги выдачи и время ответа. Дату и рейтинг можно задать в панели фильтров, хаб — выбрать из фасетов. Для статьи доступны оригинал на Хабре, фрагменты и объяснение BM25. Веб-ресурсы и шрифты загружаются с локального сервера.

### Разметка в браузере

```bash
sbt 'api/run data/pilot/index-bm25 8080 configs/eval-queries.jsonl runs/pilot-pool.jsonl runs/browser-qrels runs/pilot-bm25.jsonl'
```

Откройте `http://127.0.0.1:8080/review.html`. Судья видит запрос, метаданные, фрагменты и ссылку на статью. Ранг, оценка поиска и конфигурация прогона скрыты. Кнопка «Отложить» переходит к следующей неразмеченной паре. Сохранённые пометки лежат в `runs/browser-qrels/<судья>.jsonl` и учитываются при повторном открытии. Для другого снимка или пула используйте отдельный каталог оценок.

На `/metrics.html` доступны отчёты по прогону и судье, срезы по выборкам и классам запросов. Можно передать несколько файлов прогонов в команду запуска сервера. На странице доступны только выбранные при запуске файлы. Их имена перед расширением должны различаться.

## Раскладка и транслит

```bash
sbt 'cli/run index data/pilot/articles.jsonl data/pilot/index-lexical'
sbt 'cli/run search data/pilot/index-lexical --mode layout entxrb gfvznb'
sbt 'cli/run search data/pilot/index-lexical --mode translit джава'
sbt 'evaluation/run run data/pilot/index-lexical configs/eval-queries.jsonl runs/pilot-translit.jsonl translit'
```

В CLI, HTTP и браузере доступны режимы `bm25`, `layout`, `translit` и `lexical` (раскладка и транслит вместе). HTTP принимает `mode` в поиске и объяснении. Ответ поиска показывает добавленные варианты. Исходные слова остаются в запросе, а варианты имеют вес 0,55 от исходного веса соответствующего поля.

Раскладка исправляет только токены, для которых новый вариант встречается в индексе, а исходный отсутствует. Для транслита используются двусторонние пары из `core/src/main/resources/habrsearch/translit.tsv`. При построении индекса рядом появляется `translit-candidates.tsv`: это совпадающие по приблизительной транслитерации пары «латинский тег — русское слово из этой же статьи» и число статей, в которых найдена пара. В поиске автоматически используются пары с подтверждением минимум в двух статьях.

На пилоте новое поколение индекса сохранило полный порядок BM25 на всех 100 запросах. Режим транслита изменил первую десятку у 21 запроса. Из пяти запросов проверки раскладки четыре получили выдачу там, где BM25 вернул пустой ответ. Эти числа показывают срабатывание механизма. Качество выдачи оценивается по размеченному пулу.

## Поиск по коду

```bash
sbt 'cli/run index data/pilot/articles.jsonl data/pilot/index-code'
sbt 'cli/run search data/pilot/index-code --mode code java.lang.OutOfMemoryError'
sbt 'evaluation/run run data/pilot/index-code configs/eval-queries.jsonl runs/pilot-code.jsonl code'
```

Для поиска по коду соберите новое поколение индекса. Режим `code` ищет по прозе и отдельным полям кода. `technical` также использует раскладку и транслит. Целые идентификаторы проверяются с учётом регистра. Части имён camelCase и snake_case ищутся независимо от регистра. В кодовой ветви полные имена исключений и последовательности вида `at package.Class.method(...)` получают увеличенный вес.

Двойные кавычки в кодовом режиме задают обязательную последовательность токенов внутри одного блока. Регистр и пунктуация в этой последовательности учитываются, пробелы между токенами могут отличаться. При вставке обычного стектрейса кавычки в нём относятся к тексту стека. Если совпадение найдено в кодовом поле, веб-поиск показывает фрагмент кода с подсветкой.

На пилоте перестроенный индекс сохранил полный порядок BM25 на 100 запросах. Режим кода изменил первую десятку у 18 из 20 запросов класса «код». По запросу `java.lang.OutOfMemoryError` статья с исходным стектрейсом появилась на первом месте, в базовом прогоне исходная статья отсутствовала среди возвращённых результатов. Объединённый пул для BM25, транслита и кода содержит 1 441 пару.

## Опечатки

```bash
sbt 'cli/run index data/pilot/articles.jsonl data/pilot/index-spell'
sbt 'cli/run search data/pilot/index-spell --mode spell утчека памяти'
sbt 'evaluation/run run data/pilot/index-spell configs/eval-queries.jsonl runs/pilot-spell.jsonl spell'
```

Режим `spell` использует DirectSpellChecker поверх словоформ из заголовков и текстов. Словарь строится при новой индексации. Неизвестное слово получает до одного варианта с расстоянием до двух правок при совпадении первого символа. Поддерживаются только простые кириллические или латинские слова длиной 4–40 символов. Кавычки, составные идентификаторы, имена с внутренними заглавными буквами и стектрейсы защищены от исправления. В запросе сохраняются исходные слова, а добавленные варианты показаны в выдаче.

На пилоте режим предложил «утечка» для «утчека» и изменил топ-10 у 16 из 20 запросов с опечатками. Полноценная оценка качества требует qrels.

## Синонимы

Режим `synonym` применяет к запросу `SynonymGraphFilter` и локальный список эквивалентных технических терминов. Многословный вариант ищется как последовательность слов. Режим доступен в браузере, API, CLI и стенде оценки. Он работает с существующим индексом.

```bash
sbt 'cli/run search data/pilot/index-spell --mode synonym memory leak'
sbt 'evaluation/run run data/pilot/index-spell configs/eval-queries.jsonl runs/pilot-synonym.jsonl synonym'
```

## Лемматизация

```bash
mkdir -p data/models/morph
curl -fLSs https://raw.githubusercontent.com/explosion/spacy-lookups-data/180c5da7bead0535aee0b493910f8520bac7d966/spacy_lookups_data/data/ru_lemma_lookup.json -o data/models/morph/ru_lemma_lookup.json
sbt 'inference/run lexicon data/pilot/articles.jsonl data/models/morph/ru_lemma_lookup.json data/pilot/lemmas.tsv'
sbt 'cli/run index data/pilot/articles.jsonl data/pilot/index-lemma --lemmas data/pilot/lemmas.tsv'
sbt 'cli/run search data/pilot/index-lemma --mode lemma люди'
sbt 'evaluation/run run data/pilot/index-lemma configs/eval-queries.jsonl runs/pilot-lemma.jsonl lemma'
```

Модуль `inference` на Scala строит словарь из зафиксированной таблицы форм и лемм. Слова вне таблицы сохраняются в нижнем регистре. Таблица даёт одну лемму на словоформу, а омонимы требуют отдельного анализа. [Данные spaCy Lookups](https://github.com/explosion/spacy-lookups-data/tree/180c5da7bead0535aee0b493910f8520bac7d966)

Индекс копирует точную версию словаря в своё поколение. Scala использует его при индексации, запросе и подсветке. На пилоте приложение построило таблицу из 59 035 строк. Сравнивайте `bm25` и `lemma` на одном поколении индекса.

## Автодополнение

При построении нового индекса Lucene сохраняет `suggestions.fst`. Подсказки строятся из заголовков и тегов. Часто встречающиеся теги получают больший вес, а вес заголовка частично учитывает рейтинг статьи. Регистр запроса не влияет на совпадение. Браузер запрашивает до восьми подсказок для префикса от двух символов. Используйте Enter для поиска по выбранному тексту.

```bash
sbt 'cli/run index data/pilot/articles.jsonl data/pilot/index-suggest'
sbt 'api/run data/pilot/index-suggest 8080'
curl -fsS 'http://127.0.0.1:8080/v1/suggest?prefix=ObjectOut&limit=5'
```

На семи контрольных префиксах пилота ожидаемый заголовок или тег попал в первые пять вариантов. Этот показатель проверяет автодополнение, для поиска сохраняются отдельные метрики.

## Векторный индекс E5

Модель и словарь зависимостей хранятся локально. Подойдёт официальный `model.onnx`. Если процессор поддерживает AVX-512 VNNI, для CPU можно использовать меньший INT8-вариант, как в замере ниже. Используйте одинаковый файл для расчёта корпуса и обработки запросов. [Карточка модели](https://huggingface.co/intfloat/multilingual-e5-small) · [ONNX-файлы](https://huggingface.co/intfloat/multilingual-e5-small/tree/614241f622f53c4eeff9890bdc4f31cfecc418b3/onnx)

```bash
mkdir -p data/models/e5
e5_url=https://huggingface.co/intfloat/multilingual-e5-small/resolve/614241f622f53c4eeff9890bdc4f31cfecc418b3/onnx
e5_onnx=model_qint8_avx512_vnni.onnx
for file in tokenizer.json "$e5_onnx"; do
  curl -fLSs "$e5_url/$file" -o "data/models/e5/$file.part" &&
  mv "data/models/e5/$file.part" "data/models/e5/$file" || exit 1
done
sbt "inference/run vectors data/models/e5 $e5_onnx data/pilot/articles.jsonl data/pilot/vectors.jsonl"
sbt 'cli/run index data/pilot/articles.jsonl data/pilot/index-vector --lemmas data/pilot/lemmas.tsv --vectors data/pilot/vectors.jsonl'
sbt "inference/run e5 data/models/e5 $e5_onnx 18760"
```

Для машин без соответствующего расширения процессора установите `e5_onnx=model.onnx` перед загрузкой. Локальный сервис предоставляет `GET /v1/health` и `POST /v1/embed` с JSON `{"text":"запрос"}`. Он возвращает отпечаток модели и нормированный вектор запроса. Архив содержит SHA-256 корпуса, тот же отпечаток модели и исходные диапазоны фрагментов. При индексации каждый вектор и каждый диапазон проверяются, затем чанки сохраняются с cosine-сходством.

В JVM используются ONNX Runtime и токенизатор DJL. На пилоте из 52 статей новый расчёт на Scala построил 1 275 векторов размерности 384 за 60,85 с на CPU. Перенос изменил границы длинных окон, поэтому поисковые сравнения разных версий требуют пересборки на одном архиве векторов. Существующие индексы можно читать с теми же файлами модели и токенизатора. [ONNX Runtime для JVM](https://onnxruntime.ai/docs/get-started/with-java.html)

### Векторный и гибридный поиск

Сначала запустите локальный сервис E5 из предыдущего примера. В CLI, API, браузере и стенде оценки доступны `vector` и `hybrid`.

```bash
sbt 'cli/run search data/pilot/index-vector --mode vector Почему сериализация объектов заполняет память?'
sbt 'evaluation/run run data/pilot/index-vector configs/eval-queries.jsonl runs/pilot-vector.jsonl vector'
sbt 'evaluation/run run data/pilot/index-vector configs/eval-queries.jsonl runs/pilot-hybrid.jsonl hybrid'
```

Векторная ветвь применяет пользовательские фильтры к чанкам, получает до 300 ближайших чанков и оставляет лучший для каждой из максимум 100 статей. Гибрид объединяет этот список с первыми 100 статьями BM25. Оценка RRF равна сумме вкладов `1/(60 + ранг)` по ветвям. Выдача раскрывает ранги, ID чанка и ссылку на исходный абзац. Фасеты считаются по кандидатам.

По умолчанию JVM обращается к E5 на порту 18760. Порт можно изменить через `HABR_E5_PORT`. При недоступности модели гибрид возвращает BM25 с пояснением. Стенд оценки завершает такой прогон ошибкой, чтобы в его артефакты не попадали результаты резервного режима.

### Похожие статьи

Кнопка «Похожие» на карточке и `GET /v1/documents/{id}/similar?limit=5` доступны с векторным индексом. За представление исходной статьи берётся её первый сохранённый чанк. Lucene исключает исходную статью из поиска по векторам и возвращает максимум один результат на статью. В выдаче можно открыть фрагмент, по которому найдено совпадение. Поиск использует сохранённые векторы и работает без запущенного сервиса E5.

### Сравнение весов RRF

Режимы `hybrid-2-1` и `hybrid-1-2` используют веса BM25 и E5 соответственно. Обычный `hybrid` сохраняет веса 1:1. Для сравнения используйте один индекс и один набор запросов. BM25 и `vector` служат крайними точками 1:0 и 0:1.

```bash
sbt 'evaluation/run run data/corpus/index-vector configs/eval-queries.jsonl runs/corpus-hybrid-2-1.jsonl hybrid-2-1'
sbt 'evaluation/run run data/corpus/index-vector configs/eval-queries.jsonl runs/corpus-hybrid-1-2.jsonl hybrid-1-2'
```

Выбор веса выполняется по размеченным dev-запросам. До выбора браузер использует 1:1.

## Переранжирование

Модель BGE оценивает вместе запрос, заголовок и фрагмент каждой из первых 50 статей RRF. Для векторного кандидата берётся найденный чанк. Для кандидата только из BM25 берётся абзац с лучшим совпадением. При равных оценках сохраняется порядок RRF. Статьи за пределами первых 50 остаются в прежнем порядке. При сбое реранкера выдача показывает резервный RRF и его причину.

ONNX INT8 берётся из зафиксированного экспорта исходной модели. Сервис работает на JVM через модуль `inference`. [Исходная модель BAAI](https://huggingface.co/BAAI/bge-reranker-v2-m3) · [ONNX-экспорт](https://huggingface.co/onnx-community/bge-reranker-v2-m3-ONNX/tree/6f5ff65298512715a1e669753bc754d2bc8f367b/onnx)

```bash
mkdir -p data/models/reranker
reranker_url=https://huggingface.co/onnx-community/bge-reranker-v2-m3-ONNX/resolve/6f5ff65298512715a1e669753bc754d2bc8f367b
for file in tokenizer.json onnx/model_int8.onnx; do
  target=data/models/reranker/${file##*/}
  curl -fLSs "$reranker_url/$file" -o "$target.part" &&
  mv "$target.part" "$target" || exit 1
done
sbt 'inference/run rerank data/models/reranker 18761'
sbt 'cli/run search data/corpus/index-vector --mode rerank Как найти утечку памяти в Java?'
```

По умолчанию JVM обращается к реранкеру на порту 18761. Задайте `HABR_RERANK_PORT`, чтобы изменить порт. Для оценки используйте режим `rerank` в `evaluation/run run`; резервные ответы отклоняются стендом.

На контрольной паре BGE оценил фрагмент о heap dump выше постороннего текста. Живой запрос на индексе из 370 статей изменил порядок первых результатов. Переранжирование до 50 кандидатов заняло 15,78 с в одном замере на CPU с четырьмя потоками. Этот замер не заменяет p95 или оценку релевантности по qrels.

## Запрос с фильтрами

Кнопка «Распознать фильтры» извлекает из запроса хабы, даты и минимальный рейтинг, потом запускает поиск по оставшейся фразе. Фильтры можно снять в выдаче. Явно заданные фильтры имеют приоритет.

```bash
curl -fsS http://127.0.0.1:8080/v1/parse \
  -H 'Content-Type: application/json' \
  -d '{"query":"статьи про JVM за 2024 год с рейтингом от 10"}'
```

В `POST /v1/search` можно передать `parse_query: true`. По умолчанию используются правила для дат, годов, рейтинга и явно названных хабов. Для разбора с моделью запустите локальный сервер с совместимым `/v1/chat/completions`, задайте `HABR_FILTER_MODEL` и при необходимости `HABR_FILTER_PORT` (по умолчанию 11434). При ошибке модели используется исходный запрос. [Совместимый API Ollama](https://docs.ollama.com/api/openai-compatibility)

## Исходники и сборка интерфейса

Команды Scala объявлены через `@main`. Логика браузера лежит в `web-client/src` на Scala 3. При сборке API sbt связывает клиент Scala.js и включает сгенерированный `workspace.js` в ресурсы. В `web` хранятся HTML, CSS и локальные шрифты. Для отдельной проверки клиента запустите `sbt 'webClient/fastLinkJS'`.

## MCP

Запустите локальный поисковый API, например на порту 8080. Адаптер предоставляет `search`, `get_document`, `get_passage`, `find_similar` и `filter` через stdio и Streamable HTTP. Для похожих статей нужен векторный индекс. Поддержка векторных запросов зависит от запущенного E5.

```bash
sbt 'mcp/stageMcp'
java @mcp/target/mcp-launch.args stdio 8080
java @mcp/target/mcp-launch.args http 8080 8081
```

Для stdio задайте клиенту команду `java` и аргументы `@/абсолютный/путь/к/mcp/target/mcp-launch.args`, `stdio`, `8080`. Для HTTP укажите `http://127.0.0.1:8081/mcp`. Сервер HTTP принимает JSON-RPC на loopback. Выдача ограничена 16 КиБ полезного ответа, сокращённые списки отмечаются полем `truncated`. [Спецификация MCP](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)

## Агент с проверяемыми источниками

Агент работает через локальный сервер с совместимым `/v1/chat/completions`. Задайте имя модели из этого сервера и его порт при запуске поискового API.

```bash
HABR_AGENT_MODEL=habr-qwen HABR_AGENT_PORT=11434 \
  sbt 'api/run data/pilot/index-scala 8080'
curl -fsS http://127.0.0.1:8080/v1/agent -H 'Content-Type: application/json' \
  -d '{"question":"Почему растёт память при ObjectOutputStream?"}'
```

В браузере введите вопрос и нажмите «Спросить агента». Ответ показывает шаги и ссылки вида `/?passage=1112048-0`, которые открывают абзац в текущем индексе. Агенту доступны пять инструментов MCP, до шести вызовов за один вопрос. Сервер включает в источники только абзацы, достигнутые через `get_passage`. Успешные ответы и шаги записываются в локальный JSONL `runs/agent.jsonl`. Путь задаётся через `HABR_AGENT_LOG`. [Документация llama.cpp](https://github.com/ggml-org/llama.cpp/blob/master/tools/server/README.md)
