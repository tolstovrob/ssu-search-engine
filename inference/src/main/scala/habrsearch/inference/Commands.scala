package habrsearch.inference

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import io.circe.{Decoder, Json}
import io.circe.parser.decode
import io.circe.syntax.*

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import scala.util.control.NonFatal

@main def infer(args: String*): Unit =
  args.toList match
    case "lexicon" :: corpus :: lookup :: output :: Nil =>
      Lexicon.build(Path.of(corpus), Path.of(lookup), Path.of(output))
    case "e5" :: directory :: file :: port :: Nil =>
      Model.use(Path.of(directory), file, 2, 512, "e5-small")(serve(_, port.toInt, false))
    case "rerank" :: directory :: port :: Nil =>
      Model.use(Path.of(directory), "model_int8.onnx", 4, 384, "bge-reranker-v2-m3-int8")(serve(_, port.toInt, true))
    case "vectors" :: directory :: file :: corpus :: output :: Nil =>
      Model.use(Path.of(directory), file, 2, 512, "e5-small") { model =>
        PassageVectors.build(model, Path.of(corpus), Path.of(output))
      }
    case _ =>
      throw new IllegalArgumentException(
        "Команды: lexicon <корпус> <словарь JSON> <выход>, e5 <модель> <onnx> <порт>, rerank <модель> <порт>, vectors <модель> <onnx> <корпус> <архив>")

private case class EmbedInput(text: String) derives Decoder
private case class RankInput(query: String, passages: Vector[String]) derives Decoder

private def serve(model: Model, port: Int, ranking: Boolean): Unit =
  require(port >= 1 && port <= 65535, "Некорректный порт")
  val server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 16)
  val done = new CountDownLatch(1)
  val fingerprint = Json.obj("fingerprint" -> model.fingerprint.asJson)
  val route = if ranking then "/v1/rerank" else "/v1/embed"
  server.createContext("/", exchange => {
    def json(status: Int, body: Json): Unit =
      val bytes = body.noSpaces.getBytes(UTF_8)
      exchange.getResponseHeaders.set("Content-Type", "application/json; charset=utf-8")
      exchange.getResponseHeaders.set("Cache-Control", "no-store")
      exchange.sendResponseHeaders(status, bytes.length)
      exchange.getResponseBody.write(bytes)
    def error(status: Int, message: String): Unit = json(status, Json.obj("error" -> message.asJson))
    try
      val host = exchange.getRequestHeaders.getFirst("Host")
      if !Set(s"127.0.0.1:$port", s"localhost:$port").contains(host) ||
          exchange.getRequestHeaders.containsKey("Origin") then error(403, "Ожидается локальный клиент JVM")
      else (exchange.getRequestMethod, exchange.getRequestURI.getPath) match
        case ("GET", "/v1/health") =>
          json(200, if ranking then fingerprint else fingerprint.deepMerge(Json.obj("dimensions" -> Model.Dimension.asJson)))
        case ("POST", path) if path == route =>
          if ranking then
            val input = request[RankInput](exchange, 350000)
            checkQuery(input.query)
            require(input.passages.nonEmpty && input.passages.size <= 50 &&
              input.passages.forall(passage => passage.nonEmpty && passage.length <= 2000),
              "Нужно от 1 до 50 фрагментов длиной до 2000 символов")
            json(200, fingerprint.deepMerge(Json.obj("scores" -> model.scores(input.query, input.passages, 8).asJson)))
          else
            val input = request[EmbedInput](exchange, 16384)
            checkQuery(input.text)
            val vector = model.embeddings(Vector(s"query: ${input.text}")).head
            json(200, fingerprint.deepMerge(Json.obj("vector" -> vector.toVector.asJson)))
        case _ => error(404, "Неизвестный маршрут")
    catch
      case InvalidModelRequest(message) => error(400, message)
      case issue: IllegalArgumentException => error(400, issue.getMessage)
      case NonFatal(issue) =>
        System.err.println(s"Ошибка модели: ${issue.getMessage}")
        error(500, "Ошибка локальной модели")
    finally exchange.close()
  })
  Runtime.getRuntime.addShutdownHook(new Thread(() => { server.stop(1); done.countDown() }))
  server.start()
  println(s"Локальная модель доступна на http://127.0.0.1:$port")
  done.await()

private case class InvalidModelRequest(message: String) extends RuntimeException(message)

private def request[A: Decoder](exchange: HttpExchange, maxBytes: Int): A =
  val contentType = Option(exchange.getRequestHeaders.getFirst("Content-Type")).getOrElse("")
  require(contentType.takeWhile(_ != ';').trim.equalsIgnoreCase("application/json"), "Ожидается application/json")
  val value = exchange.getRequestBody.readNBytes(maxBytes + 1)
  require(value.length <= maxBytes, "Запрос слишком велик")
  decode[A](new String(value, UTF_8)).fold(issue => throw InvalidModelRequest(issue.getMessage), identity)

private def checkQuery(text: String): Unit =
  require(text.nonEmpty && !text.isBlank && text.length <= 512, "Ожидается непустой запрос до 512 символов")
