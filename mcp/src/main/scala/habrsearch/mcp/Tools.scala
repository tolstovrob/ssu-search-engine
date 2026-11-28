package habrsearch.mcp

import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration

final class Tools(apiPort: Int):
  require(apiPort >= 1 && apiPort <= 65535, "Некорректный порт поискового API")
  private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

  private def schema(kind: String): Json = Json.obj("type" -> kind.asJson)
  private val string = schema("string")
  private val integer = schema("integer")
  private val boolean = schema("boolean")
  private val filters = Json.obj("type" -> "object".asJson, "additionalProperties" -> false.asJson,
    "properties" -> Json.obj("hubs" -> Json.obj("type" -> "array".asJson, "items" -> string),
      "date_from" -> string, "date_to" -> string, "min_rating" -> integer))

  private def tool(name: String, description: String, required: String*)(fields: (String, Json)*): Json =
    Json.obj("name" -> name.asJson, "description" -> description.asJson,
      "inputSchema" -> Json.obj("type" -> "object".asJson, "properties" -> Json.obj(fields*),
        "required" -> required.toVector.asJson, "additionalProperties" -> false.asJson),
      "annotations" -> Json.obj("readOnlyHint" -> true.asJson, "openWorldHint" -> false.asJson))

  val catalog: Json = Json.obj("tools" -> Vector(
    tool("search", "Найти статьи Хабра. Возвращает ID и ссылки на источники.", "query")(
      "query" -> string, "mode" -> string, "filters" -> filters, "parse_query" -> boolean, "limit" -> integer),
    tool("get_document", "Получить метаданные статьи и ID фрагментов.", "id")("id" -> string, "offset" -> integer),
    tool("get_passage", "Получить фрагмент статьи для цитирования.", "id")("id" -> string, "offset" -> integer),
    tool("find_similar", "Найти статьи по сохранённому вектору указанной статьи.", "id")("id" -> string, "limit" -> integer),
    tool("filter", "Отобрать статьи по хабам, датам или рейтингу.", "filters")(
      "filters" -> filters, "query" -> string, "mode" -> string, "limit" -> integer)
  ).asJson)

  def call(name: String, args: Json, timeoutSeconds: Int = 55): Json =
    require(args.isObject, "arguments должны быть JSON-объектом")
    val cursor = args.hcursor
    def field[A: io.circe.Decoder](key: String): A =
      cursor.get[A](key).fold(issue => throw new IllegalArgumentException(issue.getMessage), identity)
    def id: String =
      val value = field[String]("id")
      require(value.matches("[A-Za-z0-9_-]{1,120}"), "Некорректный ID")
      value
    def number(key: String, default: Int, min: Int, max: Int): Int =
      val value = field[Option[Int]](key).getOrElse(default)
      require(value >= min && value <= max, s"$key должен быть от $min до $max")
      value
    def queryString: String =
      val value = field[String]("query")
      require(value.trim.nonEmpty && value.length <= 512, "Нужен непустой запрос до 512 символов")
      value
    def request(path: String, body: Option[Json] = None): Json = fetch(path, body, timeoutSeconds)
    name match
      case "search" | "filter" =>
        if name == "search" then queryString
        else require(field[Json]("filters").isObject, "filters должен быть объектом")
        request(s"/v1/$name", Some(args.deepMerge(Json.obj("limit" -> number("limit", 6, 1, 10).asJson))))
      case "get_document" => request(s"/v1/documents/$id?offset=${number("offset", 0, 0, 10000)}")
      case "get_passage" => request(s"/v1/passages/$id?offset=${number("offset", 0, 0, Int.MaxValue)}")
      case "find_similar" => request(s"/v1/documents/$id/similar?limit=${number("limit", 5, 1, 10)}")
      case _ => throw new IllegalArgumentException(s"Неизвестный инструмент: $name")

  private def fetch(path: String, body: Option[Json], timeoutSeconds: Int): Json =
    val builder = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$apiPort$path")).timeout(Duration.ofSeconds(timeoutSeconds.toLong))
    val request = body.fold(builder.GET())(value =>
      builder.header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(value.noSpaces))).build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
    val raw = scala.util.Using.resource(response.body())(_.readNBytes(65537))
    require(raw.length <= 65536, "Ответ поискового API слишком велик")
    val value = parse(new String(raw, UTF_8)).fold(
      _ => throw new IllegalArgumentException("Поисковый API вернул неверный JSON"), identity)
    if response.statusCode() != 200 then throw new IllegalArgumentException(
      value.hcursor.get[String]("error").getOrElse(s"HTTP ${response.statusCode()}"))
    val hits = value.hcursor.get[Vector[Json]]("hits").toOption
    hits.fold(value) { rows =>
      val columns = Set("id", "title", "url", "snippet", "passage_id", "passage_offset", "published_at", "hubs", "rating", "score")
      val compact = rows.map(hit => Json.fromJsonObject(hit.asObject.get.filterKeys(columns)))
      Json.obj("hits" -> compact.asJson,
        "fallback" -> value.hcursor.downField("fallback").focus.getOrElse(Json.Null),
        "applied_filters" -> value.hcursor.downField("applied_filters").focus.getOrElse(Json.Null))
    }
