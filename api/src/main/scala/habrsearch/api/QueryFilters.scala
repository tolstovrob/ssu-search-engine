package habrsearch.api

import habrsearch.core.SearchFilters
import io.circe.{Decoder, Encoder, Json}
import io.circe.parser.decode
import io.circe.syntax.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.{Duration, LocalDate}
import scala.util.Try

final case class ParseRequest(query: String, filters: Option[SearchFilters]) derives Decoder
final case class ParsedQuery(query: String, filters: SearchFilters, parser: String) derives Encoder.AsObject

private[api] object QueryFilters:
  private val dateRange = """(?iu)(?<!\S)(?:с|от)\s+(\d{4}-\d{2}-\d{2})\s+(?:по|до)\s+(\d{4}-\d{2}-\d{2})(?![\d-])""".r
  private val years = """(?iu)(?<!\S)(?:за|в)\s+(20\d\d)(?:\s*[-–—]\s*(20\d\d))?(?:\s+(?:года|годах|годы|году|год)(?!\p{L}))?(?![\d-])""".r
  private val rating = """(?iu)(?<!\S)(?:с\s+)?рейтинг(?:ом)?\s*(?:от\s+|не\s+ниже\s+|>=\s*|≥\s*)([+-]?\d{1,8})(?!\d)""".r
  private val hub = """(?iu)(?<!\S)(?:в\s+)?хаб(?:е)?\s+([a-z0-9_]+(?:-[a-z0-9_]+)*)(?![\p{L}\d_-])""".r
  private val intro = """(?iu)^(?:(?:найди(?:те)?|покажи(?:те)?)\s+)?статьи(?:\s+(?:про|о)(?=\s|$))?(?=\s|$)\s*""".r
  private lazy val http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build()

  def parse(text: String, knownHubs: Set[String]): ParsedQuery =
    require(text.length <= 512, "Запрос длиннее 512 символов")
    val unchanged = ParsedQuery(text, SearchFilters(), "original")
    if text.isBlank then unchanged
    else sys.env.get("HABR_FILTER_MODEL").filter(_.nonEmpty) match
      case Some(model) => Try(fromModel(text, knownHubs, model)).getOrElse(unchanged)
      case None => fromRules(text, knownHubs).getOrElse(unchanged)

  def merge(manual: SearchFilters, detected: SearchFilters): SearchFilters =
    val from = manual.date_from.orElse(detected.date_from)
    val to = manual.date_to.orElse(detected.date_to)
    val conflict = from.exists(start => to.exists(end => start.compareTo(end) > 0))
    SearchFilters(
      if manual.hubs.nonEmpty then manual.hubs else detected.hubs,
      if conflict then manual.date_from else from,
      if conflict then manual.date_to else to,
      manual.min_rating.orElse(detected.min_rating)
    )

  private def fromRules(text: String, known: Set[String]): Option[ParsedQuery] =
    val interval = dateRange.findFirstMatchIn(text)
    val byYear = if interval.isEmpty then years.findFirstMatchIn(text) else None
    val dateMatches = interval.orElse(byYear).toVector
    val bounds = interval.map(m => m.group(1) -> m.group(2)).orElse(byYear.map { m =>
      s"${m.group(1)}-01-01" -> s"${Option(m.group(2)).getOrElse(m.group(1))}-12-31"
    })
    val score = rating.findFirstMatchIn(text)
    val hubs = hub.findAllMatchIn(text).filter(m => known.contains(m.group(1))).take(10).toVector
    val removed = (dateMatches ++ score ++ hubs).sortBy(_.start).reverse
    if removed.isEmpty then None
    else
      val shortened = removed.foldLeft(text)((value, m) => value.patch(m.start, " ", m.end - m.start))
        .replaceAll("\\s+", " ").replaceAll("[,.;\\s]+$", "").trim
      val clean = intro.replaceFirstIn(shortened, "")
      val filters = SearchFilters(hubs.map(_.group(1)).distinct, bounds.map(_._1), bounds.map(_._2),
        score.map(_.group(1).toLong))
      Option.when(valid(filters, known))(ParsedQuery(clean, filters, "rules"))

  private def valid(filters: SearchFilters, known: Set[String]): Boolean =
    val dates = Try((filters.date_from.map(LocalDate.parse(_)), filters.date_to.map(LocalDate.parse(_))))
    filters.hubs.size <= 10 && filters.hubs.forall(known) &&
      filters.min_rating.forall(value => value >= -100_000_000 && value <= 100_000_000) &&
      dates.toOption.exists { (from, to) =>
        (from.toList ++ to.toList).forall(date => date.getYear >= 1900 && date.getYear <= 2100) &&
          from.forall(start => to.forall(end => !start.isAfter(end)))
      }

  private def fromModel(text: String, known: Set[String], model: String): ParsedQuery =
    val port = sys.env.get("HABR_FILTER_PORT").flatMap(_.toIntOption).getOrElse(11434)
    require(port >= 1 && port <= 65535, "Некорректный HABR_FILTER_PORT")
    val prompt = "Извлекай только явно заданные фильтры поиска. Верни JSON с ключами query, hubs, date_from, date_to, min_rating. " +
      "query содержит оставшуюся поисковую фразу. Даты YYYY-MM-DD включительно. Неизвестные поля заполни null, hubs — []. " +
      s"Допустимые хабы: ${known.toVector.sorted.mkString(", ")}."
    def message(role: String, content: String): Json = Json.obj("role" -> role.asJson, "content" -> content.asJson)
    val payload = Json.obj("model" -> model.asJson, "temperature" -> 0.asJson, "max_tokens" -> 256.asJson,
      "response_format" -> Json.obj("type" -> "json_object".asJson),
      "messages" -> Vector(message("system", prompt), message("user", text)).asJson)
    val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/v1/chat/completions"))
      .timeout(Duration.ofSeconds(8)).header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(payload.noSpaces)).build()
    val response = try http.send(request, HttpResponse.BodyHandlers.ofString())
      catch
        case interrupted: InterruptedException =>
          Thread.currentThread().interrupt()
          throw new IllegalStateException("Разбор запроса прерван", interrupted)
    require(response.statusCode() == 200 && response.body().length <= 65536)
    val body = decode[Json](response.body()).toTry.get
    val content = body.hcursor.downField("choices").downArray.downField("message").get[String]("content").toTry.get
    val parsed = decode[Json](content).toTry.get
    val query = parsed.hcursor.get[String]("query").toTry.get.trim
    val filters = parsed.as[SearchFilters].toTry.get
    require(query.length <= 512 && valid(filters, known))
    if filters == SearchFilters() then ParsedQuery(text, filters, "original")
    else ParsedQuery(query, filters, "model")
