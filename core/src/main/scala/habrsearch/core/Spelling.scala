package habrsearch.core

import org.apache.lucene.index.{IndexReader, Term}
import org.apache.lucene.search.spell.{DirectSpellChecker, SuggestMode}

import java.util.Locale

private[core] final class Spelling(reader: IndexReader):
  private val checker = new DirectSpellChecker()
  checker.setMinQueryLength(4)
  checker.setMaxQueryLength(40)
  checker.setMinPrefix(1)
  checker.setMaxEdits(2)
  private val tokens = """[\p{L}\d_$./+#:-]+""".r
  private val prose = """(?:[а-яё]{4,40}|[a-z]{4,40})"""

  def variants(query: String, known: String => Boolean): Vector[Expansion] =
    tokens.findAllIn(query).map(_.stripSuffix(".")).filter { token =>
      val value = token.toLowerCase(Locale.ROOT)
      value.matches(prose) && !token.drop(1).exists(_.isUpper) && !known(value)
    }.take(16).flatMap { original =>
      val term = new Term("spell_text", original.toLowerCase(Locale.ROOT))
      checker.suggestSimilar(term, 1, reader, SuggestMode.SUGGEST_WHEN_NOT_IN_INDEX)
        .headOption.map(candidate => Expansion("spelling", original, candidate.string))
    }.toVector.distinct.take(4)
