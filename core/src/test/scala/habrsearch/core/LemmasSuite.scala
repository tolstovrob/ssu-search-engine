package habrsearch.core

import org.apache.lucene.analysis.ru.RussianAnalyzer
import org.apache.lucene.analysis.tokenattributes.{CharTermAttribute, OffsetAttribute}

import scala.util.Using

class LemmasSuite extends munit.FunSuite:
  test("maps unrelated stems to the same lemma without changing query offsets or unknown words") {
    val dictionary = Map("люди" -> "человек", "людей" -> "человек")
    Using.resource(Lemmas.wrap(new RussianAnalyzer(), Some(dictionary))) { analyzer =>
      Using.resource(analyzer.tokenStream(Lemmas.Body, "Люди людей хаброморф")) { tokens =>
        val term = tokens.addAttribute(classOf[CharTermAttribute])
        val offset = tokens.addAttribute(classOf[OffsetAttribute])
        val result = Vector.newBuilder[(String, Int, Int)]
        tokens.reset()
        while tokens.incrementToken() do result += ((term.toString, offset.startOffset(), offset.endOffset()))
        tokens.end()
        assertEquals(result.result(), Vector(
          ("человек", 0, 4), ("человек", 5, 10), ("хаброморф", 11, 20)
        ))
      }
    }
  }
