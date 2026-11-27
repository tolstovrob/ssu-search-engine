package habrsearch.core

import org.apache.lucene.analysis.{Analyzer, AnalyzerWrapper}
import org.apache.lucene.analysis.ru.RussianAnalyzer
import org.apache.lucene.analysis.synonym.{SolrSynonymParser, SynonymGraphFilter}

import java.io.InputStreamReader
import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Using

private[core] object Synonyms:
  def analyzer(): Analyzer =
    val russian = new RussianAnalyzer()
    try
      val parser = new SolrSynonymParser(true, true, russian)
      val resource = getClass.getResourceAsStream("/habrsearch/synonyms.txt")
      Using.resource(new InputStreamReader(resource, UTF_8))(parser.parse)
      val synonyms = parser.build()
      new AnalyzerWrapper(Analyzer.PER_FIELD_REUSE_STRATEGY):
        override protected def getWrappedAnalyzer(field: String): Analyzer = russian

        override protected def wrapComponents(
            field: String, components: Analyzer.TokenStreamComponents
        ): Analyzer.TokenStreamComponents =
          val graph = new SynonymGraphFilter(components.getTokenStream, synonyms, false)
          new Analyzer.TokenStreamComponents(components.getSource, graph)

        override def close(): Unit =
          try super.close()
          finally russian.close()
    catch
      case issue: Exception =>
        russian.close()
        throw issue
