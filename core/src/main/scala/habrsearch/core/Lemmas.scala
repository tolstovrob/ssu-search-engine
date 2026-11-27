package habrsearch.core

import org.apache.lucene.analysis.{Analyzer, AnalyzerWrapper, LowerCaseFilter, StopFilter, TokenFilter, TokenStream}
import org.apache.lucene.analysis.ru.RussianAnalyzer
import org.apache.lucene.analysis.standard.StandardTokenizer
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[core] object Lemmas:
  val Title = "title_lemma"
  val Body = "body_lemma"
  val Dictionary = "lemmas.tsv"

  def load(index: Path): Option[Map[String, String]] =
    val path = index.resolve(Dictionary)
    if !Files.isRegularFile(path) then None
    else Some(Using.resource(Files.lines(path)) { lines =>
      lines.iterator().asScala.zipWithIndex.map { (line, i) =>
        line.split("\\t", -1) match
          case Array(form, lemma) if form.nonEmpty && lemma.nonEmpty => form -> lemma
          case _ => throw new IllegalArgumentException(s"$path:${i + 1}: ожидается пара словоформа–лемма")
      }.toMap
    })

  def wrap(base: Analyzer, dictionary: Option[Map[String, String]]): Analyzer =
    dictionary.fold(base) { terms =>
      val normalizer = new Analyzer():
        override protected def createComponents(fieldName: String): Analyzer.TokenStreamComponents =
          val input = new StandardTokenizer()
          val lower = new LowerCaseFilter(input)
          val content = new StopFilter(lower, RussianAnalyzer.getDefaultStopSet())
          new Analyzer.TokenStreamComponents(input, new LemmaFilter(content, terms))

      new AnalyzerWrapper(Analyzer.PER_FIELD_REUSE_STRATEGY):
        override protected def getWrappedAnalyzer(fieldName: String): Analyzer = fieldName match
          case Title | Body => normalizer
          case _ => base

        override def close(): Unit =
          try super.close()
          finally
            try normalizer.close()
            finally base.close()
    }

  private final class LemmaFilter(source: TokenStream, dictionary: Map[String, String]) extends TokenFilter(source):
    private val term = addAttribute(classOf[CharTermAttribute])

    override def incrementToken(): Boolean =
      if !input.incrementToken() then false
      else
        dictionary.get(term.toString).foreach(lemma => term.setEmpty().append(lemma))
        true
