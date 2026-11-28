package habrsearch.core

import io.circe.Encoder
import io.circe.parser.decode
import org.apache.lucene.search.highlight.SimpleHTMLEncoder
import org.apache.lucene.util.BytesRef
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute
import org.apache.lucene.facet.{FacetsCollector, FacetsCollectorManager}
import org.apache.lucene.facet.sortedset.{DefaultSortedSetDocValuesReaderState, SortedSetDocValuesFacetCounts}
import org.apache.lucene.document.LongPoint
import org.apache.lucene.index.{DirectoryReader, FieldInfos, MultiTerms, ReaderUtil, Term}
import org.apache.lucene.search.*
import org.apache.lucene.search.uhighlight.{DefaultPassageFormatter, UnifiedHighlighter}
import org.apache.lucene.search.similarities.BM25Similarity
import org.apache.lucene.store.FSDirectory
import org.apache.lucene.util.QueryBuilder

import java.nio.file.Path
import java.time.{LocalDate, ZoneOffset}
import scala.jdk.CollectionConverters.*
import scala.util.Using

final case class SearchHit(
    id: String, title: String, url: String, snippet: String, published_at: String,
    hubs: Vector[String], tags: Vector[String], author: Option[String], rating: Option[Long], score: Float,
    snippet_kind: String = "prose", passage_id: Option[String] = None,
    passage_offset: Option[Int] = None, chunk_id: Option[String] = None, ranking: Option[Ranking] = None
) derives Encoder.AsObject

final case class FacetValue(value: String, count: Int) derives Encoder.AsObject

final case class SearchResponse(
    hits: Vector[SearchHit], facets: Map[String, Vector[FacetValue]], expansions: Vector[Expansion] = Vector.empty,
    facet_scope: String = "matches", fallback: Option[String] = None
)
    derives Encoder.AsObject

final case class SearchFilters(
    hubs: Vector[String] = Vector.empty, date_from: Option[String] = None,
    date_to: Option[String] = None, min_rating: Option[Long] = None
) derives Encoder.AsObject

object SearchFilters:
  given io.circe.Decoder[SearchFilters] = io.circe.Decoder.instance { json =>
    for
      hubs <- json.get[Option[Vector[String]]]("hubs")
      from <- json.get[Option[String]]("date_from")
      to <- json.get[Option[String]]("date_to")
      rating <- json.get[Option[Long]]("min_rating")
    yield SearchFilters(hubs.getOrElse(Vector.empty), from, to, rating)
  }

final case class DocumentSummary(
    id: String, title: String, url: String, published_at: String, author: Option[String],
    hubs: Vector[String], tags: Vector[String], passages: Vector[PassageReference]
) derives Encoder.AsObject

final case class PassageReference(id: String, ordinal: Int, kind: String, section: Option[String])
    derives Encoder.AsObject

final case class PassageExcerpt(
    id: String, article_id: String, text: String, kind: String, section: Option[String],
    url: String, next_offset: Option[Int]
) derives Encoder.AsObject

final class SearchIndex private (
    directory: FSDirectory,
    reader: DirectoryReader,
    aliases: Map[String, Vector[String]],
    lemmas: Option[Map[String, String]],
    suggestions: Option[Suggestions],
    vectors: Option[VectorManifest]
) extends AutoCloseable:
  private val searcher = new IndexSearcher(reader)
  searcher.setSimilarity(new BM25Similarity())
  private val analyzer = Lemmas.wrap(CodeSearch.analyzer(), lemmas)
  private val analyzerQueries = new QueryBuilder(analyzer)
  private val synonymAnalyzer = Synonyms.analyzer()
  private val synonymQueries = new QueryBuilder(synonymAnalyzer)
  synonymQueries.setAutoGenerateMultiTermSynonymsPhraseQuery(true)
  private val spelling = new Spelling(reader)
  private val articles = new TermQuery(new Term("kind", "article"))
  private val highlighter = UnifiedHighlighter.builder(searcher, analyzer)
    .withFormatter(new DefaultPassageFormatter("<mark>", "</mark>", " … ", true))
    .withMaxLength(50000).build()

  private val codeHighlighter = UnifiedHighlighter.builder(searcher, analyzer)
    .withFormatter(new DefaultPassageFormatter("<mark>", "</mark>", " … ", true))
    .withMaxLength(50000).withMaxNoHighlightPassages(0).build()

  private lazy val facetState = Option(FieldInfos.getMergedFieldInfos(reader)
    .fieldInfo(org.apache.lucene.facet.FacetsConfig.DEFAULT_INDEX_FIELD_NAME))
    .map(_ => new DefaultSortedSetDocValuesReaderState(reader, IndexBuilder.facetsConfig()))

  def search(
      text: String, limit: Int = 10, withFacets: Boolean = false,
      filters: SearchFilters = SearchFilters(), filterOnly: Boolean = false, mode: SearchMode = SearchMode.Baseline
  ): SearchResponse =
    require(text.length <= 512, "Запрос длиннее 512 символов")
    require(limit >= 1 && limit <= 100, "Лимит должен быть от 1 до 100")
    if !filterOnly && (mode == SearchMode.VectorSearch || mode.fusionWeights.nonEmpty) then
      semantic(text.trim, limit, filters, withFacets, mode)
    else lexical(text, limit, withFacets, filters, filterOnly, mode)

  private val hitFields = Set("article_id", "title", "canonical_url", "published_at", "hubs", "tags", "author", "rating").asJava

  private def hit(document: org.apache.lucene.document.Document, score: Float, snippet: String, kind: String): SearchHit =
    SearchHit(document.get("article_id"), document.get("title"), document.get("canonical_url"),
      boundedSnippet(snippet), document.get("published_at"), document.getValues("hubs").toVector,
      document.getValues("tags").toVector, Option(document.get("author")),
      Option(document.getField("rating")).map(_.numericValue().longValue()), score, kind)

  private def semantic(
      text: String, limit: Int, filters: SearchFilters, withFacets: Boolean, mode: SearchMode
  ): SearchResponse =
    if text.isEmpty then return SearchResponse(Vector.empty, Map.empty, facet_scope = "candidates")
    val candidates = try vectorHits(text, filters)
    catch
      case issue: EmbeddingUnavailable if mode.fusionWeights.nonEmpty =>
        return lexical(text, limit, withFacets, filters, false, SearchMode.Baseline)
          .copy(fallback = Some(s"BM25: ${issue.getMessage}"))
    val words =
      if mode.fusionWeights.nonEmpty then lexical(text, 100, false, filters, false, SearchMode.Baseline).hits
      else Vector.empty
    val depth = if mode == SearchMode.Rerank || mode == SearchMode.HybridMmr then math.max(limit, 50) else limit
    val hits = mode.fusionWeights.fold(candidates.take(depth))(weights =>
      SemanticSearch.fuse(words, candidates, depth, weights))
    val facets = if withFacets then candidateFacets((words ++ candidates).map(_.id).distinct) else Map.empty
    val ordered = if mode == SearchMode.HybridMmr then SemanticSearch.diversify(hits, limit) else hits.take(limit)
    val response = SearchResponse(ordered, facets, facet_scope = "candidates")
    if mode != SearchMode.Rerank || hits.isEmpty then response
    else
      try response.copy(hits = rerankHits(text, hits).take(limit))
      catch
        case issue: EmbeddingUnavailable => response.copy(fallback = Some(s"RRF: ${issue.getMessage}"))

  private def rerankHits(text: String, hits: Vector[SearchHit]): Vector[SearchHit] =
    val stored = searcher.storedFields()
    val inputs = hits.take(50).map { hit =>
      val chunk = hit.chunk_id.flatMap { id =>
        searcher.search(new TermQuery(new Term("chunk_id", id)), 1).scoreDocs.headOption
          .map(point => stored.document(point.doc, Set("chunk_text").asJava).get("chunk_text"))
      }
      val lexicalPassage = Option.when(chunk.isEmpty) {
        val query = new BooleanQuery.Builder()
          .add(new TermQuery(new Term("kind", "passage")), BooleanClause.Occur.FILTER)
          .add(new TermQuery(new Term("article_id", hit.id)), BooleanClause.Occur.FILTER)
        Option(analyzerQueries.createBooleanQuery("passage_text", text))
          .foreach(query.add(_, BooleanClause.Occur.SHOULD))
        searcher.search(query.build(), 1).scoreDocs.headOption
          .map(point => stored.document(point.doc, Set("passage_text", "passage_id").asJava))
      }.flatten
      val excerpt = chunk.orElse(lexicalPassage.map(_.get("passage_text")))
      val linked = lexicalPassage.fold(hit)(doc =>
        hit.copy(passage_id = Option(doc.get("passage_id")), passage_offset = Some(0)))
      linked -> s"${hit.title.take(300)}\n${excerpt.getOrElse("").take(1500)}"
    }
    val scores = SemanticSearch.rerank(text, inputs.map(_._2))
    SemanticSearch.applyScores(inputs.map(_._1) ++ hits.drop(inputs.size), scores)

  private def parents(ids: Vector[String]): Query =
    new BooleanQuery.Builder().add(articles, BooleanClause.Occur.FILTER)
      .add(new TermInSetQuery("article_id", ids.map(id => new BytesRef(id)).asJava), BooleanClause.Occur.FILTER)
      .build()

  private def candidateFacets(ids: Vector[String]): Map[String, Vector[FacetValue]] =
    if ids.isEmpty then Map.empty
    else collectFacets(FacetsCollectorManager.search(searcher, parents(ids), 1, new FacetsCollectorManager()).facetsCollector())

  private def vectorHits(text: String, filters: SearchFilters): Vector[SearchHit] =
    val manifest = vectors.getOrElse(throw new EmbeddingUnavailable("Откройте индекс с векторами E5"))
    nearest(SemanticSearch.embed(text, manifest), filters)

  def similar(id: String, limit: Int = 5): Option[Vector[SearchHit]] =
    require(limit >= 1 && limit <= 10, "Лимит похожих статей должен быть от 1 до 10")
    if vectors.isEmpty then throw new EmbeddingUnavailable("Откройте индекс с векторами E5")
    val selector = new TermQuery(new Term("chunk_id", s"$id-v-0"))
    searcher.search(selector, 1).scoreDocs.headOption.flatMap { found =>
      val leaves = reader.leaves()
      val leaf = leaves.get(ReaderUtil.subIndex(found.doc, leaves))
      val localId = found.doc - leaf.docBase
      val embeddings = leaf.reader().getFloatVectorValues(VectorArchive.FieldName)
      Option.when(embeddings != null && embeddings.advance(localId) == localId) {
        nearest(embeddings.vectorValue().clone(), SearchFilters(), Some(id)).take(limit)
      }
    }

  lazy val hubNames: Set[String] = Option(MultiTerms.getTerms(reader, "hubs")).fold(Set.empty[String]) { terms =>
    val iterator = terms.iterator()
    Iterator.continually(iterator.next()).takeWhile(_ != null).map(_.utf8ToString()).toSet
  }

  def hasVectors: Boolean = vectors.nonEmpty

  private def nearest(vector: Array[Float], filters: SearchFilters, exclude: Option[String] = None): Vector[SearchHit] =
    val filter = new BooleanQuery.Builder()
      .add(new TermQuery(new Term("kind", "chunk")), BooleanClause.Occur.FILTER)
    addFilters(filter, filters, "chunk_")
    exclude.foreach(id => filter.add(new TermQuery(new Term("article_id", id)), BooleanClause.Occur.MUST_NOT))
    val query = new KnnFloatVectorQuery(VectorArchive.FieldName, vector, 300, filter.build())
    val stored = searcher.storedFields()
    val seen = scala.collection.mutable.Set.empty[String]
    val chunks = searcher.search(query, 300).scoreDocs.iterator.map { point =>
      (stored.document(point.doc), point.score)
    }.filter((doc, _) => seen.add(doc.get("article_id"))).take(100).toVector
    if chunks.isEmpty then Vector.empty
    else
      val ids = chunks.map(_._1.get("article_id"))
      val metadata = searcher.search(parents(ids), ids.size).scoreDocs.iterator.map { point =>
        val doc = stored.document(point.doc, hitFields)
        doc.get("article_id") -> doc
      }.toMap
      chunks.zipWithIndex.flatMap { case ((chunk, score), position) =>
        val id = chunk.get("article_id")
        val span = decode[Vector[ChunkSpan]](chunk.get("chunk_spans")).toOption.flatMap(_.headOption)
        metadata.get(id).map { doc =>
          hit(doc, score, SimpleHTMLEncoder.htmlEncode(chunk.get("chunk_text").take(400)), "semantic")
            .copy(passage_id = span.map(_.passage_id), passage_offset = span.map(_.start_utf16),
              chunk_id = Some(chunk.get("chunk_id")), ranking = Some(Ranking(None, Some(position + 1), Some(score))))
        }
      }

  private def lexical(
      text: String, limit: Int, withFacets: Boolean, filters: SearchFilters, filterOnly: Boolean, mode: SearchMode
  ): SearchResponse =
    val expansions = if filterOnly then Vector.empty else expanded(text, mode)
    val query = buildQuery(text, filters, filterOnly, expansions, mode)
    val dateOrder = new Sort(new SortField("published_millis", SortField.Type.LONG, true), SortField.FIELD_DOC)
    val (top, facets) =
      if withFacets then
        val manager = new FacetsCollectorManager()
        val result =
          if filterOnly then FacetsCollectorManager.search(searcher, query, limit, dateOrder, true, manager)
          else FacetsCollectorManager.search(searcher, query, limit, manager)
        (result.topDocs, collectFacets(result.facetsCollector))
      else
        val result =
          if filterOnly then searcher.search(query, limit, dateOrder, true)
          else searcher.search(query, limit)
        (result, Map.empty[String, Vector[FacetValue]])
    val snippets = highlighter.highlight(if mode == SearchMode.Lemma then Lemmas.Body else "body", query, top)
    val codeSnippets =
      if mode.usesCode && !filterOnly && top.scoreDocs.nonEmpty then
        val parts = codeHighlighter.highlight(CodeSearch.Parts, query, top)
        if CodeSearch.quotedPhrases(text).isEmpty then parts
        else
          val literals = codeHighlighter.highlight(CodeSearch.Phrase, query, top)
          parts.zip(literals).map((part, literal) => Option(literal).getOrElse(part))
      else Array.empty[String]
    val stored = searcher.storedFields()
    val hits = top.scoreDocs.iterator.zip(snippets).zipWithIndex.map { case ((matchDoc, prose), offset) =>
      val document = stored.document(matchDoc.doc, hitFields)
      val code = codeSnippets.lift(offset).flatMap(Option(_))
      hit(document, matchDoc.score, code.orElse(Option(prose)).getOrElse(""), if code.nonEmpty then "code" else "prose")
    }.toVector
    SearchResponse(hits, facets, expansions)

  def explain(
      text: String, id: String, filters: SearchFilters = SearchFilters(), mode: SearchMode = SearchMode.Baseline
  ): Option[String] =
    require(text.length <= 512, "Запрос длиннее 512 символов")
    if mode == SearchMode.VectorSearch || mode.fusionWeights.nonEmpty then
      val results = search(text, 100, filters = filters, mode = mode)
      return results.hits.find(_.id == id).map { hit =>
        val detail = hit.ranking.map(value =>
          s"Ранг BM25: ${value.bm25_rank.fold("—")(_.toString)}; ранг вектора: ${value.vector_rank.fold("—")(_.toString)}; сходство Lucene: ${value.vector_score.fold("—")(_.toString)}")
        val reranker = hit.ranking.flatMap(_.reranker_score).map(score => s"Оценка cross-encoder: $score")
        (Vector(s"${mode.id}: ${hit.score}") ++ detail ++ reranker ++ hit.chunk_id.map(chunk => s"Лучший чанк: $chunk") ++ results.fallback).mkString("\n")
      }
    val selector = new BooleanQuery.Builder()
      .add(articles, BooleanClause.Occur.FILTER)
      .add(new TermQuery(new Term("article_id", id)), BooleanClause.Occur.FILTER).build()
    searcher.search(selector, 1).scoreDocs.headOption
      .map(found => searcher.explain(buildQuery(text, filters, false, expanded(text, mode), mode), found.doc).toString)

  def suggest(prefix: String, limit: Int = 8): Vector[String] =
    val text = prefix.strip()
    require(text.length <= 128, "Префикс длиннее 128 символов")
    require(limit >= 1 && limit <= 8, "Лимит подсказок должен быть от 1 до 8")
    suggestions.map(_.complete(text, limit)).getOrElse(Vector.empty)

  def document(id: String, offset: Int): Option[DocumentSummary] =
    require(offset >= 0 && offset <= 10000, "Некорректное смещение")
    val selector = articleQuery(id)
    val stored = searcher.storedFields()
    searcher.search(selector, 1).scoreDocs.headOption.map { found =>
      val doc = stored.document(found.doc, Set("article_id", "title", "canonical_url", "published_at",
        "author", "hubs", "tags").asJava)
      val children = new BooleanQuery.Builder()
        .add(new TermQuery(new Term("kind", "passage")), BooleanClause.Occur.FILTER)
        .add(new TermQuery(new Term("article_id", id)), BooleanClause.Occur.FILTER).build()
      val references = searcher.search(children, offset + 30).scoreDocs.iterator.drop(offset).map { hit =>
        val child = stored.document(hit.doc, Set("passage_id", "ordinal", "passage_kind", "section").asJava)
        PassageReference(child.get("passage_id"), child.getField("ordinal").numericValue().intValue(),
          child.get("passage_kind"), Option(child.get("section")))
      }.toVector
      DocumentSummary(id, doc.get("title"), doc.get("canonical_url"), doc.get("published_at"),
        Option(doc.get("author")), doc.getValues("hubs").toVector, doc.getValues("tags").toVector, references)
    }

  def passage(id: String, offset: Int): Option[PassageExcerpt] =
    require(offset >= 0, "Смещение должно быть неотрицательным")
    val stored = searcher.storedFields()
    searcher.search(new TermQuery(new Term("passage_id", id)), 1).scoreDocs.headOption.flatMap { hit =>
      val child = stored.document(hit.doc)
      val articleId = child.get("article_id")
      val body = child.get("passage_text")
      require(offset <= body.length, "Смещение выходит за пределы фрагмента")
      val tentativeEnd = math.min(body.length.toLong, offset.toLong + 2000).toInt
      val end =
        if tentativeEnd < body.length && Character.isLowSurrogate(body.charAt(tentativeEnd)) then tentativeEnd - 1
        else tentativeEnd
      require(offset == body.length || !Character.isLowSurrogate(body.charAt(offset)), "Некорректное смещение")
      searcher.search(articleQuery(articleId), 1).scoreDocs.headOption.map { parent =>
        val url = stored.document(parent.doc, Set("canonical_url").asJava).get("canonical_url")
        PassageExcerpt(id, articleId, body.substring(offset, end), child.get("passage_kind"),
          Option(child.get("section")), url, Option.when(end < body.length)(end))
      }
    }

  private def articleQuery(id: String): Query =
    new BooleanQuery.Builder().add(articles, BooleanClause.Occur.FILTER)
      .add(new TermQuery(new Term("article_id", id)), BooleanClause.Occur.FILTER).build()

  private def expanded(text: String, mode: SearchMode): Vector[Expansion] =
    val found = scala.collection.mutable.Map.empty[String, Boolean]
    def exists(text: String): Boolean = found.getOrElseUpdate(text,
      Using.resource(analyzer.tokenStream("body", text)) { stream =>
        val token = stream.addAttribute(classOf[CharTermAttribute])
        stream.reset()
        val terms = Vector.newBuilder[String]
        while stream.incrementToken() do terms += token.toString
        stream.end()
        val analyzed = terms.result()
        analyzed.size == 1 && (reader.docFreq(new Term("title", analyzed.head)) > 0 ||
          reader.docFreq(new Term("body", analyzed.head)) > 0 ||
          (mode.usesCode && reader.docFreq(new Term(CodeSearch.Parts, text.toLowerCase(java.util.Locale.ROOT))) > 0))
      })
    if mode == SearchMode.Spell then
      if CodeSearch.stackTrace(text) then Vector.empty else spelling.variants(CodeSearch.unquoted(text), exists)
    else QueryExpansion.variants(if mode.usesCode then CodeSearch.unquoted(text) else text, mode, aliases, exists)

  private def buildQuery(
      text: String, filters: SearchFilters, filterOnly: Boolean, expansions: Vector[Expansion], mode: SearchMode
  ): Query =
    val matches = new BooleanQuery.Builder()
    require(mode != SearchMode.Lemma || lemmas.nonEmpty, "Для режима lemma соберите индекс со словарём словоформ")
    val proseQueries = if mode == SearchMode.Synonym then synonymQueries else analyzerQueries
    val titleField = if mode == SearchMode.Lemma then Lemmas.Title else "title"
    val bodyField = if mode == SearchMode.Lemma then Lemmas.Body else "body"
    val prose = if mode.usesCode then CodeSearch.unquoted(text) else text
    val literals = if mode.usesCode then CodeSearch.quotedPhrases(text) else Vector.empty
    if mode.usesCode then CodeSearch.addUnquoted(matches, analyzerQueries, prose)
    Option(proseQueries.createBooleanQuery(titleField, prose))
      .foreach(query => matches.add(new BoostQuery(query, 2f), BooleanClause.Occur.SHOULD))
    Option(proseQueries.createBooleanQuery(bodyField, prose))
      .foreach(matches.add(_, BooleanClause.Occur.SHOULD))
    for alternative <- expansions do
      for field <- Vector("title", "body") do
        Option(analyzerQueries.createBooleanQuery(field, alternative.to)).foreach { matching =>
          val weight = if field == "title" then 1.10f else 0.55f
          matches.add(new BoostQuery(matching, weight), BooleanClause.Occur.SHOULD)
        }
    if mode.usesCode then
      expansions.foreach { alternative =>
        Option(analyzerQueries.createBooleanQuery(CodeSearch.Parts, alternative.to)).foreach { matching =>
          matches.add(new BoostQuery(matching, 0.715f), BooleanClause.Occur.SHOULD)
        }
      }
    val query = new BooleanQuery.Builder().add(articles, BooleanClause.Occur.FILTER)
    if !filterOnly then
      val optional = matches.build()
      if literals.isEmpty then query.add(optional, BooleanClause.Occur.MUST)
      else
        literals.foreach(phrase => query.add(CodeSearch.literal(analyzerQueries, phrase), BooleanClause.Occur.MUST))
        if !optional.clauses().isEmpty then query.add(optional, BooleanClause.Occur.SHOULD)
    addFilters(query, filters, "")
    query.build()

  private def addFilters(query: BooleanQuery.Builder, filters: SearchFilters, prefix: String): Unit =
    require(filters.hubs.size <= 10 && filters.hubs.forall(_.matches("[A-Za-z0-9_-]{1,80}")), "Некорректные хабы")
    if filters.hubs.nonEmpty then
      val hubs = new BooleanQuery.Builder()
      filters.hubs.distinct.foreach(hub => hubs.add(new TermQuery(new Term(prefix + "hubs", hub)), BooleanClause.Occur.SHOULD))
      query.add(hubs.build(), BooleanClause.Occur.FILTER)
    def utcStart(date: LocalDate): Long = date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli
    val from = filters.date_from.map(s => utcStart(LocalDate.parse(s))).getOrElse(Long.MinValue)
    val to = filters.date_to.map(s => utcStart(LocalDate.parse(s).plusDays(1)) - 1).getOrElse(Long.MaxValue)
    require(from <= to, "Начало диапазона позже окончания")
    if filters.date_from.nonEmpty || filters.date_to.nonEmpty then
      query.add(LongPoint.newRangeQuery(prefix + "published_millis", from, to), BooleanClause.Occur.FILTER)
    filters.min_rating.foreach(rating =>
      query.add(LongPoint.newRangeQuery(prefix + "rating", rating, Long.MaxValue), BooleanClause.Occur.FILTER))

  private def collectFacets(collector: FacetsCollector): Map[String, Vector[FacetValue]] =
    facetState.map { state =>
      val counts = new SortedSetDocValuesFacetCounts(state, collector)
      IndexBuilder.facetDimensions.flatMap { dim =>
        Option(counts.getTopChildren(20, dim)).map { result =>
          dim -> result.labelValues.toVector.map(value => FacetValue(value.label, value.value.intValue()))
        }
      }.toMap
    }.getOrElse(Map.empty)

  private def boundedSnippet(html: String): String =
    if html.length <= 400 then html
    else
      val end = if Character.isHighSurrogate(html.charAt(390)) then 390 else 391
      val prefix = html.take(end)
      val openTag = prefix.lastIndexOf('<')
      val openEntity = prefix.lastIndexOf('&')
      val cleanTag = if openTag > prefix.lastIndexOf('>') then prefix.take(openTag) else prefix
      val clean = if openEntity > prefix.lastIndexOf(';') then cleanTag.take(openEntity) else cleanTag
      val suffix = if clean.lastIndexOf("<mark>") > clean.lastIndexOf("</mark>") then "</mark>" else ""
      clean + suffix + " …"

  override def close(): Unit =
    Using.Manager { use =>
      use(directory)
      use(reader)
      use(analyzer)
      use(synonymAnalyzer)
      suggestions.foreach(value => use(value))
    }.get

object SearchIndex:
  def open(path: Path): SearchIndex =
    val directory = FSDirectory.open(path)
    try
      val aliases = QueryExpansion.load(path)
      val dictionary = Lemmas.load(path)
      val reader = DirectoryReader.open(directory)
      try
        val suggestions = new Suggestions(directory)
        try
          val loaded = suggestions.load()
          if !loaded then suggestions.close()
          new SearchIndex(directory, reader, aliases, dictionary, Option.when(loaded)(suggestions), VectorArchive.manifest(path))
        catch
          case error: Exception =>
            suggestions.close()
            throw error
      catch
        case error: Exception =>
          reader.close()
          throw error
    catch
      case error: Exception =>
        directory.close()
        throw error
