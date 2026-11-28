package habrsearch.eval

import habrsearch.core.{SearchIndex, SearchMode}
import io.circe.{Decoder, Encoder}
import io.circe.parser.decode
import io.circe.syntax.*

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.{Random, Using}
import scala.util.control.NonFatal

final case class QuerySpec(id: String, query: String, category: String, split: String) derives Decoder
final case class Run(query_id: String, docs: Vector[String], millis: Double) derives Decoder, Encoder.AsObject
final case class Candidate(query_id: String, article_id: String) derives Decoder, Encoder.AsObject
final case class Judgment(query_id: String, article_id: String, grade: Int) derives Decoder, Encoder.AsObject
final case class Metrics(
    queries: Int, judged_at_10: Int, p_at_10: Option[Double],
    mrr_at_10: Option[Double], ndcg_at_10: Option[Double], ndcg_queries: Int,
    pooled_recall_at_50: Option[Double], recall_queries: Int, p50_ms: Double, p95_ms: Double
) derives Encoder.AsObject

@main def evaluate(args: String*): Unit = Evaluation.run(args.toList)

object Evaluation:
  private[eval] def run(args: List[String]): Unit =
    try args match
      case "agent-run" :: port :: cases :: output :: Nil => AgentEvaluation.run(port.toInt, cases, output)
      case "agent-summary" :: file :: Nil => AgentEvaluation.summarize(file)
      case "run" :: index :: queries :: output :: modes if modes.size <= 1 =>
        val mode = SearchMode.parse(modes.headOption.getOrElse("bm25"))
        val specs = read[QuerySpec](queries)
        require(specs.nonEmpty && specs.map(_.id).distinct.size == specs.size, "Ожидаются уникальные ID запросов")
        Using.resource(SearchIndex.open(Path.of(index))) { search =>
          specs.take(10).foreach(spec => search.search(spec.query, 50, mode = mode))
          val rows = specs.map { spec =>
            val start = System.nanoTime()
            val response = search.search(spec.query, 50, mode = mode)
            require(response.fallback.isEmpty, response.fallback.getOrElse(""))
            val docs = response.hits.map(_.id)
            Run(spec.id, docs, (System.nanoTime() - start) / 1e6)
          }
          write(output, rows)
        }
      case "pool" :: output :: files if files.nonEmpty =>
        val candidates = files.flatMap(read[Run]).flatMap { run =>
          (run.docs.take(10) ++ run.docs.slice(10, 50).zipWithIndex.collect {
            case (doc, offset) if offset % 5 == 0 => doc
          }).map(Candidate(run.query_id, _))
        }.distinct.sortBy(entry => (entry.query_id, entry.article_id))
        write(output, new Random(42).shuffle(candidates))
      case "score" :: queries :: qrels :: file :: Nil =>
        println(report(read[QuerySpec](queries), read[Judgment](qrels), read[Run](file))("splits").asJson.spaces2)
      case _ => throw new IllegalArgumentException(
        "Команды: agent-run <порт> <задания> <выход>; agent-summary <прогон>; run <индекс> <запросы> <выход> [режим]; pool <выход> <прогон...>; score <запросы> <оценки> <прогон>"
      )
    catch
      case NonFatal(error) =>
        System.err.println(error.getMessage)
        sys.exit(1)

  def report(
      queries: Vector[QuerySpec], judgments: Vector[Judgment], runs: Vector[Run]
  ): Map[String, Map[String, Metrics]] =
    val specs = queries.map(spec => spec.id -> spec).toMap
    require(judgments.forall(j => j.grade >= 0 && j.grade <= 2), "Оценки должны быть 0, 1 или 2")
    require(judgments.map(j => (j.query_id, j.article_id)).distinct.size == judgments.size,
      "Для каждой пары запрос–статья нужна одна итоговая оценка")
    val byQuery = judgments.groupMap(_.query_id)(j => j.article_id -> j.grade).view.mapValues(_.toMap).toMap
    require(runs.nonEmpty && runs.forall(run => specs.contains(run.query_id)), "Прогон содержит неизвестный запрос")
    def grouped(key: QuerySpec => String): Map[String, Metrics] =
      runs.groupBy(run => key(specs(run.query_id))).view.mapValues(rows => score(rows, byQuery)).toMap
    Map("splits" -> grouped(_.split), "classes" -> grouped(_.category),
      "all" -> Map("all" -> score(runs, byQuery)))

  def read[A: Decoder](file: String): Vector[A] =
    Using.resource(Files.lines(Path.of(file))) { input =>
      input.iterator().asScala.zipWithIndex.filterNot(_._1.isBlank).map { (line, index) =>
        decode[A](line).fold(error => throw new IllegalArgumentException(s"$file:${index + 1}: ${error.getMessage}"), identity)
      }.toVector
    }

  def write[A: Encoder](file: String, rows: Iterable[A]): Unit =
    val path = Path.of(file).toAbsolutePath
    Files.createDirectories(path.getParent)
    val temp = Files.createTempFile(path.getParent, ".eval-", ".jsonl")
    try
      Using.resource(Files.newBufferedWriter(temp)) { writer =>
        rows.foreach { row =>
          writer.write(row.asJson.noSpaces)
          writer.newLine()
        }
      }
      Files.move(temp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(temp)

  private def score(rows: Vector[Run], byQuery: Map[String, Map[String, Int]]): Metrics =
    val annotated = rows.map(run => run -> byQuery.getOrElse(run.query_id, Map.empty[String, Int]))
    val judged = annotated.collect {
      case (run, grades) if grades.nonEmpty && run.docs.take(10).forall(grades.contains) =>
        (run.docs.take(10).map(grades), grades.values.toVector.sorted.reverse.take(10))
    }
    val precision = judged.map((top, _) => top.count(_ == 2) / 10.0)
    val reciprocal = judged.map { (top, _) =>
      val first = top.indexOf(2)
      if first < 0 then 0.0 else 1.0 / (first + 1)
    }
    val ndcg = judged.collect { case (top, ideal) if dcg(ideal) > 0 => dcg(top) / dcg(ideal) }
    val recall = annotated.flatMap { (run, grades) =>
      val relevant = grades.collect { case (id, 2) => id }.toSet
      Option.when(relevant.nonEmpty)(run.docs.take(50).distinct.count(relevant.contains).toDouble / relevant.size)
    }
    val latency = rows.map(_.millis).sorted
    def quantile(p: Double): Double = latency(math.ceil(p * latency.size).toInt - 1)
    Metrics(rows.size, judged.size, average(precision), average(reciprocal), average(ndcg), ndcg.size,
      average(recall), recall.size, quantile(0.50), quantile(0.95))

  private def dcg(grades: Vector[Int]): Double =
    grades.zipWithIndex.map((grade, offset) => (math.pow(2, grade) - 1) / (math.log(offset + 2) / math.log(2))).sum

  private def average(values: Vector[Double]): Option[Double] =
    Option.when(values.nonEmpty)(values.sum / values.size)
