package habrsearch.core

import io.circe.Encoder
import org.apache.lucene.analysis.ru.RussianAnalyzer
import org.apache.lucene.facet.{FacetsCollector, FacetsCollectorManager}
import org.apache.lucene.facet.sortedset.{DefaultSortedSetDocValuesReaderState, SortedSetDocValuesFacetCounts}
import org.apache.lucene.index.{DirectoryReader, Term}
import org.apache.lucene.search.*
import org.apache.lucene.search.uhighlight.{DefaultPassageFormatter, UnifiedHighlighter}
import org.apache.lucene.search.similarities.BM25Similarity
import org.apache.lucene.store.FSDirectory
import org.apache.lucene.util.QueryBuilder

import java.nio.file.Path
import scala.util.Using

final case class SearchHit(
    id: String, title: String, url: String, snippet: String, published_at: String,
    hubs: Vector[String], tags: Vector[String], author: Option[String], rating: Option[Long], score: Float
) derives Encoder.AsObject

final case class FacetValue(value: String, count: Int) derives Encoder.AsObject

final case class SearchResponse(hits: Vector[SearchHit], facets: Map[String, Vector[FacetValue]])
    derives Encoder.AsObject

final class SearchIndex private (
    directory: FSDirectory,
    reader: DirectoryReader
) extends AutoCloseable:
  private val searcher = new IndexSearcher(reader)
  searcher.setSimilarity(new BM25Similarity())
  private val analyzer = new RussianAnalyzer()
  private val analyzerQueries = new QueryBuilder(analyzer)
  private val articles = new TermQuery(new Term("kind", "article"))
  private val highlighter = UnifiedHighlighter.builder(searcher, analyzer)
    .withFormatter(new DefaultPassageFormatter("<mark>", "</mark>", " … ", true))
    .withMaxLength(50000).build()

  def search(text: String, limit: Int = 10, withFacets: Boolean = false): SearchResponse =
    require(text.length <= 512, "Запрос длиннее 512 символов")
    require(limit >= 1 && limit <= 100, "Лимит должен быть от 1 до 100")
    val query = buildQuery(text)
    val (top, facets) =
      if withFacets then
        val result = FacetsCollectorManager.search(searcher, query, limit, new FacetsCollectorManager())
        (result.topDocs, collectFacets(result.facetsCollector))
      else (searcher.search(query, limit), Map.empty[String, Vector[FacetValue]])
    val snippets = highlighter.highlight("body", query, top)
    val stored = searcher.storedFields()
    val hits = top.scoreDocs.iterator.zip(snippets).map { (matchDoc, snippet) =>
      val document = stored.document(matchDoc.doc)
      SearchHit(
        document.get("article_id"), document.get("title"), document.get("canonical_url"),
        boundedSnippet(Option(snippet).getOrElse("")),
        document.get("published_at"), document.getValues("hubs").toVector,
        document.getValues("tags").toVector, Option(document.get("author")),
        Option(document.getField("rating")).map(_.numericValue().longValue()), matchDoc.score
      )
    }.toVector
    SearchResponse(hits, facets)

  def explain(text: String, id: String): Option[String] =
    require(text.length <= 512, "Запрос длиннее 512 символов")
    val selector = new BooleanQuery.Builder()
      .add(articles, BooleanClause.Occur.FILTER)
      .add(new TermQuery(new Term("article_id", id)), BooleanClause.Occur.FILTER).build()
    searcher.search(selector, 1).scoreDocs.headOption
      .map(found => searcher.explain(buildQuery(text), found.doc).toString)

  private def buildQuery(text: String): Query =
    val matches = new BooleanQuery.Builder()
    Option(analyzerQueries.createBooleanQuery("title", text))
      .foreach(query => matches.add(new BoostQuery(query, 2f), BooleanClause.Occur.SHOULD))
    Option(analyzerQueries.createBooleanQuery("body", text))
      .foreach(matches.add(_, BooleanClause.Occur.SHOULD))
    new BooleanQuery.Builder().add(articles, BooleanClause.Occur.FILTER)
      .add(matches.build(), BooleanClause.Occur.MUST).build()

  private def collectFacets(collector: FacetsCollector): Map[String, Vector[FacetValue]] =
    if org.apache.lucene.index.FieldInfos.getMergedFieldInfos(reader).fieldInfo(FacetsConfigField) == null then Map.empty
    else
      val state = new DefaultSortedSetDocValuesReaderState(reader, IndexBuilder.facetsConfig())
      val counts = new SortedSetDocValuesFacetCounts(state, collector)
      IndexBuilder.facetDimensions.flatMap { dim =>
        Option(counts.getTopChildren(20, dim)).map { result =>
          dim -> result.labelValues.toVector.map(value => FacetValue(value.label, value.value.intValue()))
        }
      }.toMap

  private val FacetsConfigField = org.apache.lucene.facet.FacetsConfig.DEFAULT_INDEX_FIELD_NAME

  private def boundedSnippet(html: String): String =
    if html.length <= 400 then html
    else
      val prefix = html.take(391)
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
    }.get

object SearchIndex:
  def open(path: Path): SearchIndex =
    val directory = FSDirectory.open(path)
    try new SearchIndex(directory, DirectoryReader.open(directory))
    catch
      case error: Exception =>
        directory.close()
        throw error
