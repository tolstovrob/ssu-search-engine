package habrsearch.core

import java.nio.file.{Files, Path}
import java.util.Locale
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using

enum SearchMode(val id: String, val fixesLayout: Boolean, val expandsScripts: Boolean, val usesCode: Boolean = false):
  case Baseline extends SearchMode("bm25", false, false)
  case Layout extends SearchMode("layout", true, false)
  case Translit extends SearchMode("translit", false, true)
  case Lexical extends SearchMode("lexical", true, true)
  case Spell extends SearchMode("spell", false, false)
  case Lemma extends SearchMode("lemma", false, false)
  case Synonym extends SearchMode("synonym", false, false)
  case Code extends SearchMode("code", false, false, true)
  case Technical extends SearchMode("technical", true, true, true)

  case VectorSearch extends SearchMode("vector", false, false)
  case Hybrid extends SearchMode("hybrid", false, false)
  case HybridMmr extends SearchMode("hybrid-mmr", false, false)
  case HybridLexical extends SearchMode("hybrid-2-1", false, false)
  case HybridVector extends SearchMode("hybrid-1-2", false, false)

  case Rerank extends SearchMode("rerank", false, false)

  def fusionWeights: Option[(Int, Int)] = this match
    case Hybrid | HybridMmr | Rerank => Some((1, 1))
    case HybridLexical => Some((2, 1))
    case HybridVector => Some((1, 2))
    case _ => None

object SearchMode:
  def parse(value: String): SearchMode =
    values.find(_.id == value).getOrElse(throw new IllegalArgumentException(
      s"Неизвестный режим '$value'. Доступны: ${values.map(_.id).mkString(", ")}"))

final case class Expansion(kind: String, from: String, to: String) derives io.circe.Encoder.AsObject

private[core] object QueryExpansion:
  val candidatesFile = "translit-candidates.tsv"
  private val english = "qwertyuiop[]asdfghjkl;'zxcvbnm,."
  private val russian = "йцукенгшщзхъфывапролджэячсмитьбю"
  private val toRussian = english.zip(russian).toMap
  private val toEnglish = russian.zip(english).toMap
  private val token = """[\p{L}\d]+""".r
  private val keyToken = """[\p{L}\d\[\];',.]+""".r
  private val latinWord = "[a-z][a-z0-9]{2,39}"
  private val cyrillicWord = "[а-яё]{3,40}"
  private val romanization = Map(
    'а' -> "a", 'б' -> "b", 'в' -> "v", 'г' -> "g", 'д' -> "d", 'е' -> "e", 'ё' -> "e",
    'ж' -> "zh", 'з' -> "z", 'и' -> "i", 'й' -> "y", 'к' -> "k", 'л' -> "l", 'м' -> "m",
    'н' -> "n", 'о' -> "o", 'п' -> "p", 'р' -> "r", 'с' -> "s", 'т' -> "t", 'у' -> "u",
    'ф' -> "f", 'х' -> "kh", 'ц' -> "ts", 'ч' -> "ch", 'ш' -> "sh", 'щ' -> "sch",
    'ъ' -> "", 'ы' -> "y", 'ь' -> "", 'э' -> "e", 'ю' -> "yu", 'я' -> "ya"
  )

  private def lower(text: String): String = text.toLowerCase(Locale.ROOT)
  private def soundKey(text: String): String =
    text.flatMap(c => romanization.getOrElse(c, c.toString))
      .replace("ck", "k").replace("ph", "f").replace("dzh", "j")
      .replaceAll("(.)\\1+", "$1")

  def load(index: Path): Map[String, Vector[String]] =
    val manual = Using.resource(scala.io.Source.fromResource("habrsearch/translit.tsv")) { resource =>
      resource.getLines().map(_.split("\\t").toVector).collect { case Vector(a, b) => (a, b) }.toVector
    }
    val path = index.resolve(candidatesFile)
    val observed =
      if Files.isRegularFile(path) then Files.readAllLines(path).asScala.toVector
        .map(_.split("\\t").toVector).collect {
          case Vector(a, b, support) if support.toIntOption.exists(_ >= 2) => (a, b)
        }
      else Vector.empty
    (manual ++ observed).flatMap { (a, b) => Vector(a -> b, b -> a) }
      .groupMap(_._1)(_._2).view.mapValues(_.distinct.take(3)).toMap

  def variants(text: String, mode: SearchMode, aliases: Map[String, Vector[String]], exists: String => Boolean): Vector[Expansion] =
    if mode == SearchMode.Baseline then Vector.empty
    else
      val terms = lower(text)
      val layout =
        if mode.fixesLayout then keyToken.findAllIn(terms).flatMap { value =>
          val fixed =
            if value.matches("[a-z\\[\\];',.]{3,}") then Some(value.map(c => toRussian.getOrElse(c, c)))
            else if value.matches(cyrillicWord) then Some(value.map(c => toEnglish.getOrElse(c, c)))
            else None
          fixed.filter(candidate => candidate != value && !exists(value) && exists(candidate))
            .map(candidate => Expansion("layout", value, candidate))
        }.toVector
        else Vector.empty
      val crossScript =
        if mode.expandsScripts then token.findAllIn(terms).flatMap { value =>
          aliases.getOrElse(value, Vector.empty).filter(exists).map(Expansion("translit", value, _))
        }.toVector
        else Vector.empty
      (layout ++ crossScript).distinct.take(12)

  final class Collector:
    private val counts = mutable.Map.empty[(String, String), Int]

    def observe(article: CorpusArticle): Unit =
      val tags = article.tags.iterator.map(lower).map(_.trim).filter(_.matches(latinWord)).toSet
      if tags.nonEmpty then
        val expected = tags.groupBy(soundKey)
        val russianWords = token.findAllIn(lower(s"${article.title} ${article.body.take(12000)}"))
          .filter(_.matches(cyrillicWord)).toSet
        for word <- russianWords; tag <- expected.getOrElse(soundKey(word), Set.empty[String]) do
          counts((tag, word)) = counts.getOrElse((tag, word), 0) + 1

    def save(directory: Path): Unit =
      val rows = counts.toVector.sortBy { case ((tag, word), count) => (-count, tag, word) }
        .map { case ((tag, word), count) => s"$tag\t$word\t$count" }
      Files.write(directory.resolve(candidatesFile), rows.asJava)
