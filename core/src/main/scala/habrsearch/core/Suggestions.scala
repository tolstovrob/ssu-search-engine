package habrsearch.core

import org.apache.lucene.analysis.standard.StandardAnalyzer
import org.apache.lucene.search.suggest.InputIterator
import org.apache.lucene.search.suggest.analyzing.AnalyzingSuggester
import org.apache.lucene.store.{Directory, IOContext}
import org.apache.lucene.util.BytesRef

import java.util.Locale
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[core] final class Suggestions(directory: Directory) extends AutoCloseable:
  private val analyzer = new StandardAnalyzer()
  private val lookup = new AnalyzingSuggester(directory, "suggest", analyzer)
  private val filename = "suggestions.fst"

  def load(): Boolean =
    directory.listAll().contains(filename) &&
      Using.resource(directory.openInput(filename, IOContext.DEFAULT))(lookup.load)

  def save(entries: Iterator[(String, Long)]): Unit =
    lookup.build(new InputIterator:
      private var currentWeight = 0L

      override def next(): BytesRef =
        if !entries.hasNext then null
        else
          val (label, weight) = entries.next()
          currentWeight = weight
          new BytesRef(label)

      override def weight(): Long = currentWeight
      override def payload(): BytesRef = null
      override def hasPayloads(): Boolean = false
      override def contexts(): java.util.Set[BytesRef] = null
      override def hasContexts(): Boolean = false
    )
    Using.resource(directory.createOutput(filename, IOContext.DEFAULT))(lookup.store)

  def complete(prefix: String, limit: Int): Vector[String] =
    val text = prefix.strip()
    require(text.length <= 128, "Префикс длиннее 128 символов")
    require(limit >= 1 && limit <= 8, "Лимит подсказок должен быть от 1 до 8")
    if text.length < 2 || !text.exists(_.isLetterOrDigit) then Vector.empty
    else lookup.lookup(text, null, false, limit).asScala.iterator.map(_.key.toString).toVector

  override def close(): Unit = analyzer.close()

private[core] object Suggestions:
  final class Collector:
    private val entries = mutable.Map.empty[String, (String, Long)]

    def observe(article: CorpusArticle): Unit =
      val quality = article.rating.getOrElse(0L).max(0L).min(80L)
      add(article.title, 25L + quality)
      article.tags.distinct.foreach(tag => add(tag, 55L))

    private def add(value: String, weight: Long): Unit =
      val title = value.replaceAll("(?U)\\s+", " ").strip()
      if title.length >= 2 && title.length <= 128 && title.exists(_.isLetterOrDigit) then
        val key = title.toLowerCase(Locale.ROOT)
        entries.updateWith(key) {
          case Some((surface, previous)) => Some((surface, weight + previous))
          case None => Some((title, weight))
        }

    def save(directory: Directory): Unit =
      val sorted = entries.valuesIterator.toVector.sortBy(_._1)
      if sorted.nonEmpty then
        Using.resource(new Suggestions(directory))(_.save(sorted.iterator))
