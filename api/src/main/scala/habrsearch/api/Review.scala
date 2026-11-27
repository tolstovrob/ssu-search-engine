package habrsearch.api

import habrsearch.core.SearchIndex
import habrsearch.eval.{Candidate, Judgment, Main as Evaluation, QuerySpec, Run}
import io.circe.{Decoder, Json}
import io.circe.syntax.*

import java.nio.file.{Files, Path}

final case class ReviewInput(judge: String, query_id: String, article_id: String, grade: Int) derives Decoder

final class Review(
    queriesPath: String, poolPath: String, judgmentsPath: String, runPaths: List[String]
):
  private val queries = Evaluation.read[QuerySpec](queriesPath)
  private val byId = queries.map(query => query.id -> query).toMap
  private val pool = Evaluation.read[Candidate](poolPath)
  private val candidates = pool.toSet
  private val runs = runPaths.map { path =>
    val id = Path.of(path).getFileName.toString.stripSuffix(".jsonl")
    id -> Evaluation.read[Run](path)
  }.toMap
  require(pool.size == candidates.size && pool.forall(pair => byId.contains(pair.query_id)),
    "Каждая пара в пуле должна быть уникальна и ссылаться на известный запрос")
  require(runs.size == runPaths.size, "Имена прогонов должны различаться")

  private def pathFor(judge: String): Path =
    require(judge.matches("[A-Za-z0-9_-]{1,40}"), "Идентификатор судьи должен содержать 1–40 букв латиницы, цифр, дефисов или подчёркиваний")
    Path.of(judgmentsPath, s"$judge.jsonl")

  private def judgments(judge: String): Vector[Judgment] =
    val path = pathFor(judge)
    if Files.exists(path) then Evaluation.read[Judgment](path.toString) else Vector.empty

  def next(index: SearchIndex, judge: String, offset: Int): Json =
    require(offset >= 0 && offset <= pool.size, "Некорректное смещение пула")
    val grades = judgments(judge).map(j => Candidate(j.query_id, j.article_id)).toSet
    val ordered = pool.indices.drop(offset) ++ pool.indices.take(offset)
    val position = ordered.find(i => !grades.contains(pool(i)))
    val task = position.map { i =>
      val pair = pool(i)
      val doc = index.document(pair.article_id, 0)
        .getOrElse(throw new IllegalArgumentException(s"Статья ${pair.article_id} отсутствует в индексе"))
      val spec = byId(pair.query_id)
      Json.obj("query_id" -> pair.query_id.asJson, "query" -> spec.query.asJson,
        "article" -> doc.asJson, "next_offset" -> (i + 1).asJson)
    }
    Json.obj("task" -> task.asJson, "reviewed" -> grades.intersect(candidates).size.asJson,
      "total" -> pool.size.asJson)

  def record(input: ReviewInput): Unit = synchronized {
    val candidate = Candidate(input.query_id, input.article_id)
    require(candidates.contains(candidate), "Пара отсутствует в пуле")
    require(input.grade >= 0 && input.grade <= 2, "Оценка должна быть 0, 1 или 2")
    val path = pathFor(input.judge)
    val existing = judgments(input.judge)
    val updated = existing.filterNot(j => j.query_id == input.query_id && j.article_id == input.article_id) :+
      Judgment(input.query_id, input.article_id, input.grade)
    if updated != existing then Evaluation.write(path.toString, updated)
  }

  def metrics(judge: String, runId: Option[String]): Json =
    val grades = judgments(judge)
    val selected = runId.orElse(runs.keys.toVector.sorted.headOption)
    val report = selected.map { id =>
      val rows = runs.getOrElse(id, throw new IllegalArgumentException("Неизвестный прогон"))
      Evaluation.report(queries, grades, rows)
    }
    Json.obj("run_id" -> selected.asJson, "runs" -> runs.keys.toVector.sorted.asJson,
      "judgments" -> grades.size.asJson, "metrics" -> report.asJson)
