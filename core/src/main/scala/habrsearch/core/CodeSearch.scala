package habrsearch.core

import org.apache.lucene.analysis.{Analyzer, AnalyzerWrapper, LowerCaseFilter}
import org.apache.lucene.analysis.core.WhitespaceTokenizer
import org.apache.lucene.analysis.miscellaneous.WordDelimiterGraphFilter
import org.apache.lucene.analysis.pattern.PatternTokenizer
import org.apache.lucene.analysis.core.FlattenGraphFilter
import org.apache.lucene.analysis.ru.RussianAnalyzer
import org.apache.lucene.analysis.standard.StandardAnalyzer
import org.apache.lucene.document.{Document, Field, StringField, TextField}
import org.apache.lucene.index.Term
import org.apache.lucene.search.*
import org.apache.lucene.util.QueryBuilder

import java.util.regex.Pattern

private[core] object CodeSearch:
  val Exact = "code_exact"
  val Parts = "code_parts"
  val Phrase = "code_phrase"

  private val identifier = """[\p{L}_$][\p{L}\p{N}_$]*(?:(?:[./]|::)[\p{L}\p{N}_$]+)*(?:\+\+|#)?""".r
  private val frame = """(?m)(?:^|\s)at\s+([\p{L}\p{N}_$]+(?:\.[\p{L}\p{N}_$]+)+)\s*\(""".r
  private val quoted = """"([^"\r\n]{1,300})"""".r
  private val words = Pattern.compile("[\\p{L}\\p{N}_$]+")
  private val flags = WordDelimiterGraphFilter.GENERATE_WORD_PARTS |
    WordDelimiterGraphFilter.GENERATE_NUMBER_PARTS | WordDelimiterGraphFilter.SPLIT_ON_CASE_CHANGE |
    WordDelimiterGraphFilter.SPLIT_ON_NUMERICS | WordDelimiterGraphFilter.PRESERVE_ORIGINAL

  def analyzer(indexing: Boolean = false): Analyzer =
    // Index postings require a flattened graph. Query analysis retains token alternatives.
    val text = new RussianAnalyzer()
    val spelling = new StandardAnalyzer()
    val parts = new Analyzer():
      override protected def createComponents(fieldName: String): Analyzer.TokenStreamComponents =
        val input = new PatternTokenizer(words, 0)
        val split = new WordDelimiterGraphFilter(input, flags, null)
        val output = new LowerCaseFilter(if indexing then new FlattenGraphFilter(split) else split)
        new Analyzer.TokenStreamComponents(input, output)

      override def getPositionIncrementGap(fieldName: String): Int = 100

    val phrase = new Analyzer():
      override protected def createComponents(fieldName: String): Analyzer.TokenStreamComponents =
        val input = new WhitespaceTokenizer()
        new Analyzer.TokenStreamComponents(input)

      override def getPositionIncrementGap(fieldName: String): Int = 100

    new AnalyzerWrapper(Analyzer.PER_FIELD_REUSE_STRATEGY):
      override protected def getWrappedAnalyzer(fieldName: String): Analyzer = fieldName match
        case Parts => parts
        case Phrase => phrase
        case "spell_text" => spelling
        case _ => text

      override def close(): Unit =
        try super.close()
        finally
          try text.close()
          finally
            try parts.close()
            finally
              try phrase.close()
              finally spelling.close()

  def add(document: Document, blocks: Vector[String]): Unit =
    for block <- blocks if block.nonEmpty do
      document.add(new TextField(Parts, block, Field.Store.YES))
      document.add(new TextField(Phrase, block, Field.Store.YES))
      val tokens = identifiers(block).filter(_.length <= 512).toSet
      tokens.toVector.sorted.foreach(value => document.add(new StringField(Exact, value, Field.Store.NO)))

  private def identifiers(text: String): Vector[String] =
    identifier.findAllIn(text).flatMap { symbol =>
      symbol +: symbol.split("[./:]+").toVector
    }.filter(_.nonEmpty).toVector.distinct

  def stackTrace(query: String): Boolean =
    query.startsWith("Exception in thread ") || frame.findFirstIn(query).nonEmpty

  def quotedPhrases(query: String): Vector[String] =
    if stackTrace(query) then Vector.empty
    else quoted.findAllMatchIn(query).map(_.group(1).trim).filter(_.nonEmpty).toVector.distinct

  def unquoted(query: String): String =
    if stackTrace(query) then query.trim else quoted.replaceAllIn(query, " ").trim

  def addUnquoted(builder: BooleanQuery.Builder, queries: QueryBuilder, text: String): Unit =
    identifiers(text).take(30).foreach { symbol =>
      val structured = symbol.exists(c => c == '_' || c == '.' || c == '/' || c == '+' || c == '#' || c == ':' || c == '$') ||
        symbol.drop(1).exists(_.isUpper)
      val isFailure = Vector("Error", "Exception", "Throwable").exists(symbol.endsWith)
      val weight = if isFailure then 4.0f else if structured then 2.2f else 1.1f
      builder.add(new BoostQuery(new TermQuery(new Term(Exact, symbol)), weight), BooleanClause.Occur.SHOULD)
    }
    frame.findAllMatchIn(text).map(_.group(1)).toSet.toVector.sorted.take(8).foreach { method =>
      builder.add(new BoostQuery(new TermQuery(new Term(Exact, method)), 3.5f), BooleanClause.Occur.SHOULD)
    }

    Option(queries.createBooleanQuery(Parts, text)).foreach(query =>
      builder.add(new BoostQuery(query, 1.3f), BooleanClause.Occur.SHOULD))

  def literal(queries: QueryBuilder, text: String): Query =
    val choices = new BooleanQuery.Builder()
    Option(queries.createPhraseQuery(Phrase, text)).foreach(choices.add(_, BooleanClause.Occur.SHOULD))
    if identifier.matches(text) then
      choices.add(new TermQuery(new Term(Exact, text)), BooleanClause.Occur.SHOULD)
    choices.build()
