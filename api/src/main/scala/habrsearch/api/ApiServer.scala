package habrsearch.api

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import habrsearch.core.{EmbeddingUnavailable, SearchFilters, SearchIndex, SearchMode}
import io.circe.{Decoder, Json}
import io.circe.parser.decode
import io.circe.syntax.*

import java.net.{InetSocketAddress, URLDecoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.time.DateTimeException
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors}
import scala.util.Using
import scala.util.control.NonFatal

final case class SearchRequest(
    query: Option[String], limit: Option[Int], filters: Option[SearchFilters], mode: Option[String], parse_query: Option[Boolean]
) derives Decoder

final case class ExplainRequest(query: String, id: String, filters: Option[SearchFilters], mode: Option[String]) derives Decoder

@main def serve(args: String*): Unit = ApiServer.run(args)

private object ApiServer:
  def run(args: Seq[String]): Unit =
    require(args.length == 2 || args.length >= 5,
      "Команда: api/run <индекс> <порт> [<запросы> <пул> <каталог оценок> [прогон…]]")
    val review = Option.when(args.length >= 5)(new Review(args(2), args(3), args(4), args.drop(5).toList))
    val port = args(1).toInt
    require(port >= 1 && port <= 65535, "Некорректный порт")
    val agent = sys.env.get("HABR_AGENT_MODEL").filter(_.nonEmpty).map { model =>
      val modelPort = sys.env.get("HABR_AGENT_PORT").fold(11434)(_.toInt)
      require(modelPort >= 1 && modelPort <= 65535, "Некорректный HABR_AGENT_PORT")
      new Agent(port, model, modelPort)
    }
    val path = Path.of(args(0)).toAbsolutePath.normalize()
    Using.resource(SearchIndex.open(path)) { index =>
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 64)
      val executor = Executors.newFixedThreadPool(4)
      server.setExecutor(executor)
      server.createContext("/", exchange => handle(exchange, index, path.getFileName.toString, port, review, agent))
      val done = new CountDownLatch(1)
      Runtime.getRuntime.addShutdownHook(new Thread(() => {
        server.stop(1)
        executor.shutdown()
        done.countDown()
      }))
      server.start()
      println(s"http://127.0.0.1:$port")
      done.await()
    }

  private val assets = Map(
    "index.html" -> "text/html; charset=utf-8",
    "workspace.js" -> "text/javascript; charset=utf-8",
    "search.css" -> "text/css; charset=utf-8",
    "review.html" -> "text/html; charset=utf-8",
    "evaluation.css" -> "text/css; charset=utf-8",
    "metrics.html" -> "text/html; charset=utf-8",
    "plex-cyrillic.woff2" -> "font/woff2",
    "plex-latin.woff2" -> "font/woff2"
  )

  private def handle(exchange: HttpExchange, index: SearchIndex, snapshot: String, port: Int, review: Option[Review], agent: Option[Agent]): Unit =
    val id = UUID.randomUUID().toString
    def send(status: Int, body: Json): Unit =
      val bytes = body.noSpaces.getBytes(UTF_8)
      exchange.getResponseHeaders.set("Content-Type", "application/json; charset=utf-8")
      exchange.getResponseHeaders.set("Cache-Control", "no-store")
      exchange.getResponseHeaders.set("X-Content-Type-Options", "nosniff")
      exchange.getResponseHeaders.set("X-Request-Id", id)
      exchange.sendResponseHeaders(status, bytes.length)
      exchange.getResponseBody.write(bytes)

    def error(status: Int, message: String): Unit =
      send(status, Json.obj("error" -> message.asJson, "request_id" -> id.asJson))

    def found(value: Option[Json]): Unit =
      value.fold(error(404, "Документ или фрагмент не найден"))(send(200, _))

    try
      val host = Option(exchange.getRequestHeaders.getFirst("Host")).getOrElse("")
      val allowed = Set(s"localhost:$port", s"127.0.0.1:$port")
      val origin = Option(exchange.getRequestHeaders.getFirst("Origin"))
      if !allowed.contains(host) || origin.exists(value => !allowed.exists(h => value == s"http://$h")) then
        error(403, "Разрешён только локальный адрес сервера")
      else (exchange.getRequestMethod, exchange.getRequestURI.getPath.split("/").toList) match
        case ("GET", path) if path.isEmpty || (path.size == 2 && assets.contains(path.last)) =>
          val name = path.lastOption.getOrElse("index.html")
          Using.resource(getClass.getResourceAsStream(s"/$name")) { stream =>
            if stream == null then error(404, "Ресурс не найден")
            else
              val bytes = stream.readAllBytes()
              exchange.getResponseHeaders.set("Content-Type", assets(name))
              exchange.getResponseHeaders.set("X-Content-Type-Options", "nosniff")
              exchange.getResponseHeaders.set("Content-Security-Policy",
                "default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'")
              exchange.sendResponseHeaders(200, bytes.length)
              exchange.getResponseBody.write(bytes)
          }
        case ("GET", List("", "v1", "suggest")) =>
          val prefix = param(exchange, "prefix").getOrElse("")
          val limit = param(exchange, "limit").map(_.toInt).getOrElse(8)
          send(200, Json.obj("suggestions" -> index.suggest(prefix, limit).asJson))
        case ("GET", List("", "v1", "health")) =>
          send(200, Json.obj("status" -> "ok".asJson, "snapshot" -> snapshot.asJson))
        case ("GET", List("", "v1", "eval", "next")) =>
          review.fold(error(503, "Укажите файлы разметки при запуске сервера")) { evaluator =>
            send(200, evaluator.next(index, param(exchange, "judge").getOrElse("local"), offset(exchange)))
          }
        case ("POST", List("", "v1", "eval", "judgments")) =>
          review.fold(error(503, "Укажите файлы разметки при запуске сервера")) { evaluator =>
            evaluator.record(read[ReviewInput](exchange))
            send(200, Json.obj("saved" -> true.asJson))
          }
        case ("GET", List("", "v1", "metrics")) =>
          review.fold(error(503, "Укажите файлы разметки при запуске сервера")) { evaluator =>
            send(200, evaluator.metrics(param(exchange, "judge").getOrElse("local"), param(exchange, "run_id")))
          }
        case ("POST", List("", "v1", "agent")) =>
          agent.fold(error(503, "Задайте HABR_AGENT_MODEL для запуска агента")) { configured =>
            val question = read[AgentRequest](exchange).question
            configured.ask(question).fold(error(503, "Агент уже выполняет запрос"))(reply => send(200, reply.asJson))
          }
        case ("POST", List("", "v1", "parse")) =>
          val request = read[ParseRequest](exchange)
          val parsed = QueryFilters.parse(request.query, index.hubNames)
          send(200, parsed.copy(filters = QueryFilters.merge(request.filters.getOrElse(SearchFilters()), parsed.filters)).asJson)
        case ("POST", List("", "v1", route @ ("search" | "filter"))) =>
          val request = read[SearchRequest](exchange)
          val mode = SearchMode.parse(request.mode.getOrElse("bm25"))
          val limit = request.limit.getOrElse(10)
          require(limit >= 1 && limit <= 20, "Лимит должен быть от 1 до 20")
          val original = request.query.getOrElse("")
          val parsed = Option.when(request.parse_query.contains(true))(QueryFilters.parse(original, index.hubNames))
          val query = parsed.map(_.query).getOrElse(original)
          val filters = QueryFilters.merge(request.filters.getOrElse(SearchFilters()),
            parsed.map(_.filters).getOrElse(SearchFilters()))
          val start = System.nanoTime()
          val result = index.search(query, limit, withFacets = true, filters = filters,
            filterOnly = query.isBlank && (route == "filter" || parsed.exists(_.filters != SearchFilters())), mode = mode)
          val millis = (System.nanoTime() - start) / 1e6
          val envelope = Json.obj("request_id" -> id.asJson, "snapshot" -> snapshot.asJson, "mode" -> mode.id.asJson,
            "applied_filters" -> filters.asJson, "parsed_query" -> parsed.asJson, "timings_ms" -> Json.obj("search" -> millis.asJson),
            "facets" -> result.facets.asJson, "expansions" -> result.expansions.asJson, "facet_scope" -> result.facet_scope.asJson, "fallback" -> result.fallback.asJson, "similar_available" -> index.hasVectors.asJson)
          val response = result.hits.inits.map(hits => envelope.deepMerge(Json.obj("hits" -> hits.asJson)))
            .find(_.noSpaces.getBytes(UTF_8).length <= 65536)
          response.fold(error(413, "Выдача превышает допустимый размер"))(send(200, _))
        case ("POST", List("", "v1", "explain")) =>
          val request = read[ExplainRequest](exchange)
          found(index.explain(request.query, request.id, request.filters.getOrElse(SearchFilters()),
            SearchMode.parse(request.mode.getOrElse("bm25")))
            .map(value => {
              val preview = value.take(4000)
              Json.obj("explanation" -> preview.asJson, "truncated" -> (value.length > preview.length).asJson)
            }))
        case ("GET", List("", "v1", "documents", article, "similar")) =>
          val limit = param(exchange, "limit").map(_.toInt).getOrElse(5)
          found(index.similar(article, limit).map(hits => Json.obj("hits" -> hits.asJson)))
        case ("GET", List("", "v1", "documents", article)) =>
          val start = offset(exchange)
          found(index.document(article, start).map(_.asJson))
        case ("GET", List("", "v1", "passages", passage)) =>
          found(index.passage(passage, offset(exchange)).map(_.asJson))
        case _ => error(404, "Маршрут не найден")
    catch
      case issue: IllegalArgumentException => error(400, issue.getMessage)
      case issue: DateTimeException => error(400, issue.getMessage)
      case issue: AgentUnavailable => error(503, issue.getMessage)
      case issue: EmbeddingUnavailable => error(503, issue.getMessage)
      case NonFatal(issue) =>
        System.err.println(s"$id ${issue.getClass.getSimpleName}: ${issue.getMessage}")
        error(500, "Ошибка сервера")
    finally exchange.close()

  private def read[A: Decoder](exchange: HttpExchange): A =
    val contentType = Option(exchange.getRequestHeaders.getFirst("Content-Type")).getOrElse("")
    require(contentType.takeWhile(_ != ';').trim.equalsIgnoreCase("application/json"), "Ожидается application/json")
    val bytes = exchange.getRequestBody.readNBytes(16385)
    require(bytes.length <= 16384, "Запрос слишком велик")
    decode[A](new String(bytes, UTF_8)).fold(
      issue => throw new IllegalArgumentException(s"Некорректный JSON: ${issue.getMessage}"), identity)

  private def offset(exchange: HttpExchange): Int =
    param(exchange, "offset").map(_.toInt).getOrElse(0)

  private def param(exchange: HttpExchange, key: String): Option[String] =
    Option(exchange.getRequestURI.getRawQuery).toVector.flatMap(_.split("&"))
      .find(_.startsWith(s"$key="))
      .map(value => URLDecoder.decode(value.stripPrefix(s"$key="), UTF_8))
