package habrsearch.inference

import com.fasterxml.jackson.core.{JsonFactory, JsonToken}
import habrsearch.core.Corpus

import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.Locale
import scala.collection.mutable
import scala.util.Using

private[inference] object Lexicon:
  private val word = "[а-яё]+".r

  def build(corpus: Path, lookup: Path, output: Path): Unit =
    val observed = Corpus.read(corpus) { articles =>
      articles.flatMap(article => word.findAllIn((article.title + "\n" + article.body).toLowerCase(Locale.ROOT))).toSet
    }
    val lemmas = mutable.Set.from(observed)
    entries(lookup) { (form, lemma) => if observed.contains(form) then lemmas += lemma }
    val results = mutable.TreeMap.empty[String, String]
    entries(lookup) { (form, lemma) =>
      if lemmas.contains(lemma) || observed.contains(form) then results(form) = lemma
    }
    require(results.nonEmpty, "Словарь не содержит форм из корпуса")
    val destination = output.toAbsolutePath
    val temporary = Files.createTempFile(Files.createDirectories(destination.getParent), ".lemmas-", ".tmp")
    try
      Using.resource(Files.newBufferedWriter(temporary)) { writer =>
        results.foreach { (form, lemma) =>
          writer.write(s"$form\t$lemma")
          writer.newLine()
        }
      }
      Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(temporary)
    println(s"Словоформ в корпусе: ${observed.size}. Строк словаря: ${results.size}.")

  private def entries(file: Path)(consume: (String, String) => Unit): Unit =
    Using.resource(new JsonFactory().createParser(file.toFile)) { parser =>
      require(parser.nextToken() == JsonToken.START_OBJECT, "Нужен JSON-словарь словоформ")
      while parser.nextToken() == JsonToken.FIELD_NAME do
        val form = parser.currentName()
        require(parser.nextToken() == JsonToken.VALUE_STRING, s"Лемма для $form должна быть строкой")
        val lemma = parser.getText
        if word.matches(form) && word.matches(lemma) then consume(form, lemma)
      require(parser.currentToken() == JsonToken.END_OBJECT && parser.nextToken() == null, "Неверный JSON-словарь")
    }
