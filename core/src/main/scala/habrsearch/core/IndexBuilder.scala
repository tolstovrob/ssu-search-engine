package habrsearch.core

import org.apache.lucene.document.*
import org.apache.lucene.document.Field.Store
import org.apache.lucene.facet.FacetsConfig
import org.apache.lucene.facet.sortedset.SortedSetDocValuesFacetField
import org.apache.lucene.index.{IndexWriter, IndexWriterConfig}
import org.apache.lucene.search.similarities.BM25Similarity
import org.apache.lucene.store.FSDirectory

import java.nio.file.{Files, Path, StandardCopyOption}
import java.time.Instant
import scala.jdk.CollectionConverters.*
import scala.util.Using

object IndexBuilder:
  private[core] val facetDimensions = Vector("hubs", "tags")

  private[core] def facetsConfig(): FacetsConfig =
    val config = new FacetsConfig()
    facetDimensions.foreach(config.setMultiValued(_, true))
    config

  /** Publishes the complete generation at a new path. Existing readers keep their index. */
  def build(
      source: Path, destination: Path,
      lemmaDictionary: Option[Path] = None, vectorArchive: Option[Path] = None
  ): Int =
    val target = destination.toAbsolutePath.normalize()
    require(Files.notExists(target), s"Каталог индекса уже существует: $target")
    val parent = Files.createDirectories(target.getParent)
    val building = Files.createTempDirectory(parent, ".habr-index-")
    try
      lemmaDictionary.foreach(path => Files.copy(path, building.resolve(Lemmas.Dictionary)))
      val count = VectorArchive.use(vectorArchive, source) { vectors =>
        write(source, building, Lemmas.load(building), vectors)
      }
      Files.move(building, target, StandardCopyOption.ATOMIC_MOVE)
      count
    finally
      if Files.exists(building) then
        Using.resource(Files.walk(building)) { paths =>
          paths.sorted(java.util.Comparator.reverseOrder()).forEach(path => Files.delete(path))
        }

  private def write(
      source: Path, target: Path, lemmas: Option[Map[String, String]], vectors: Option[VectorArchive]
  ): Int =
    val facets = facetsConfig()
    Using.Manager { use =>
      val analyzer = use(Lemmas.wrap(CodeSearch.analyzer(indexing = true), lemmas))
      val directory = use(FSDirectory.open(target))
      val config = new IndexWriterConfig(analyzer).setSimilarity(new BM25Similarity())
      val writer = use(new IndexWriter(directory, config))
      val seen = scala.collection.mutable.HashSet.empty[String]
      val expansions = new QueryExpansion.Collector
      val suggestions = new Suggestions.Collector
      val count = Corpus.read(source) { articles =>
        articles.foldLeft(0) { (count, article) =>
          require(seen.add(article.id), s"Повторяющийся ID статьи: ${article.id}")
          val passages = article.passages.map(passageDocument(article.id, _))
          val chunks = vectors.map(_.documents(article)).getOrElse(Vector.empty)
          val block = (passages ++ chunks) :+ facets.build(articleDocument(article, lemmas.nonEmpty))
          writer.addDocuments(block.asJava)
          expansions.observe(article)
          suggestions.observe(article)
          count + 1
        }
      }
      require(count > 0, "В корпусе нет статей")
      vectors.foreach(_.finish(target))
      writer.commit()
      expansions.save(target)
      suggestions.save(directory)
      count
    }.get

  private def articleDocument(article: CorpusArticle, withLemmas: Boolean): Document =
    val document = new Document()
    document.add(new StringField("kind", "article", Store.NO))
    document.add(new StringField("article_id", article.id, Store.YES))
    document.add(new StringField("canonical_url", article.canonical_url, Store.YES))
    document.add(new TextField("title", article.title, Store.YES))
    document.add(new TextField("body", article.body, Store.YES))
    if withLemmas then
      document.add(new TextField(Lemmas.Title, article.title, Store.YES))
      document.add(new TextField(Lemmas.Body, article.body, Store.YES))
    document.add(new TextField("spell_text", article.title + "\n" + article.body, Store.NO))
    document.add(new StoredField("published_at", article.published_at))
    addNumber(document, "published_millis", Instant.parse(article.published_at).toEpochMilli)
    document.add(new StoredField("fetched_at", article.fetched_at))
    document.add(new StringField("content_hash", article.content_hash, Store.NO))
    article.author.foreach(value => document.add(new StringField("author", value, Store.YES)))
    CodeSearch.add(document, article.code_blocks)
    for (dimension, values) <- Vector("hubs" -> article.hubs, "tags" -> article.tags); value <- values.distinct do
      document.add(new StringField(dimension, value, Store.YES))
      document.add(new SortedSetDocValuesFacetField(dimension, value))
    for
      (field, counter) <- Vector("rating" -> article.rating, "views" -> article.views,
        "bookmarks" -> article.bookmarks, "comments_count" -> article.comments_count)
      value <- counter
    do addNumber(document, field, value)
    document

  private def addNumber(document: Document, field: String, value: Long): Unit =
    document.add(new LongPoint(field, value))
    document.add(new NumericDocValuesField(field, value))
    document.add(new StoredField(field, value))

  private def passageDocument(articleId: String, passage: Passage): Document =
    val document = new Document()
    document.add(new StringField("kind", "passage", Store.NO))
    document.add(new StringField("article_id", articleId, Store.YES))
    document.add(new StringField("passage_id", passage.id, Store.YES))
    document.add(new StringField("passage_kind", passage.kind, Store.YES))
    document.add(new StoredField("ordinal", passage.ordinal))
    passage.section.foreach(section => document.add(new StoredField("section", section)))
    document.add(new TextField("passage_text", passage.text, Store.YES))
    document
