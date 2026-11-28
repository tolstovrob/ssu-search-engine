package habrsearch.core

import io.circe.{Decoder, Encoder, Json}
import io.circe.parser.decode
import io.circe.syntax.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import scala.util.control.NonFatal

final class EmbeddingUnavailable(message: String, cause: Throwable = null) extends RuntimeException(message, cause)

final case class Ranking(bm25_rank: Option[Int], vector_rank: Option[Int], vector_score: Option[Float], reranker_score: Option[Float] = None)
    derives Encoder.AsObject

private[core] object SemanticSearch:
  def diversify(hits: Vector[SearchHit], limit: Int): Vector[SearchHit] =
    val tagSets = hits.map(_.tags.map(_.toLowerCase(java.util.Locale.ROOT)).toSet)
    val maxScore = hits.headOption.map(_.score.toDouble).filter(_ > 0).getOrElse(1.0)
    val candidates = scala.collection.mutable.ArrayBuffer.from(hits.indices)
    val redundancy = Array.fill(hits.size)(0.0)
    val result = Vector.newBuilder[SearchHit]
    for _ <- 0 until math.min(limit, hits.size) do
      val position = candidates.indices.maxBy { position =>
        val i = candidates(position)
        (0.8 * hits(i).score / maxScore - 0.2 * redundancy(i), -i)
      }
      val selected = candidates.remove(position)
      result += hits(selected)
      candidates.foreach { i =>
        val tags = tagSets(i)
        val other = tagSets(selected)
        val unionSize = (tags union other).size
        if unionSize > 0 then
          val overlap = (tags intersect other).size.toDouble / unionSize
          redundancy(i) = math.max(redundancy(i), overlap)
      }
    result.result()

  private case class Embedding(fingerprint: String, vector: Vector[Float]) derives Decoder
  private lazy val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

  def embed(text: String, manifest: VectorManifest): Array[Float] =
    val port = sys.env.get("HABR_E5_PORT").flatMap(_.toIntOption).getOrElse(18760)
    require(port >= 1 && port <= 65535, "Некорректный HABR_E5_PORT")
    val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/v1/embed"))
      .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(Json.obj("text" -> text.asJson).noSpaces)).build()
    try
      val response = client.send(request, HttpResponse.BodyHandlers.ofString())
      if response.statusCode() != 200 then throw new EmbeddingUnavailable(s"E5 вернул HTTP ${response.statusCode()}")
      val embedding = decode[Embedding](response.body())
        .fold(issue => throw new EmbeddingUnavailable("Неверный ответ модели E5", issue), identity)
      if embedding.fingerprint != manifest.fingerprint then
        throw new EmbeddingUnavailable("Модель E5 отличается от модели в индексе")
      VectorArchive.validate(embedding.vector, manifest.dimensions)
    catch
      case issue: EmbeddingUnavailable => throw issue
      case issue: InterruptedException =>
        Thread.currentThread().interrupt()
        throw new EmbeddingUnavailable("Запрос к E5 прерван", issue)
      case NonFatal(issue) => throw new EmbeddingUnavailable("Локальная модель E5 недоступна", issue)

  private case class Reranking(fingerprint: String, scores: Vector[Float]) derives Decoder

  def rerank(query: String, passages: Vector[String]): Vector[Float] =
    val port = sys.env.get("HABR_RERANK_PORT").flatMap(_.toIntOption).getOrElse(18761)
    require(port >= 1 && port <= 65535, "Некорректный HABR_RERANK_PORT")
    val data = Json.obj("query" -> query.asJson, "passages" -> passages.asJson).noSpaces
    val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/v1/rerank"))
      .timeout(Duration.ofSeconds(45)).header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(data)).build()
    try
      val response = client.send(request, HttpResponse.BodyHandlers.ofString())
      if response.statusCode() != 200 then throw new EmbeddingUnavailable(s"Реранкер вернул HTTP ${response.statusCode()}")
      val values = decode[Reranking](response.body())
        .fold(issue => throw new EmbeddingUnavailable("Неверный ответ реранкера", issue), identity)
      if values.fingerprint.isBlank || values.scores.size != passages.size ||
          !values.scores.forall(java.lang.Float.isFinite) then
        throw new EmbeddingUnavailable("Не совпало число оценок реранкера")
      values.scores
    catch
      case issue: EmbeddingUnavailable => throw issue
      case issue: InterruptedException =>
        Thread.currentThread().interrupt()
        throw new EmbeddingUnavailable("Запрос к реранкеру прерван", issue)
      case NonFatal(issue) => throw new EmbeddingUnavailable("Локальный реранкер недоступен", issue)

  def applyScores(hits: Vector[SearchHit], scores: Vector[Float]): Vector[SearchHit] =
    val head = hits.take(scores.size).zip(scores).zipWithIndex.sortBy { case ((_, score), index) => (-score, index) }
      .map { case ((hit, score), _) =>
        hit.copy(score = score, ranking = hit.ranking.map(_.copy(reranker_score = Some(score))))
      }
    head ++ hits.drop(scores.size)

  def fuse(
      lexical: Vector[SearchHit], semantic: Vector[SearchHit], limit: Int, weights: (Int, Int) = (1, 1)
  ): Vector[SearchHit] =
    val words = lexical.zipWithIndex.map((hit, i) => hit.id -> (hit, i + 1)).toMap
    val meaning = semantic.zipWithIndex.map((hit, i) => hit.id -> (hit, i + 1)).toMap
    (words.keySet ++ meaning.keySet).iterator.map { id =>
      val word = words.get(id)
      val vector = meaning.get(id)
      val score = (word.iterator.map(pair => weights._1.toDouble / (60 + pair._2)).sum +
        vector.iterator.map(pair => weights._2.toDouble / (60 + pair._2)).sum).toFloat
      val hit = vector.orElse(word).get._1
      hit.copy(score = score, ranking = Some(Ranking(word.map(_._2), vector.map(_._2), vector.map(_._1.score))))
    }.toVector.sortBy(hit => (-hit.score, hit.id)).take(limit)
