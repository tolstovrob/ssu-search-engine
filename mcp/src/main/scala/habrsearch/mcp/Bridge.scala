package habrsearch.mcp

import com.sun.net.httpserver.HttpServer
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*

import java.io.{BufferedReader, InputStreamReader, PrintWriter, OutputStreamWriter}
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CountDownLatch, Executors}
import scala.util.control.NonFatal

@main def bridge(args: String*): Unit =
  args.toList match
    case "stdio" :: api :: Nil =>
      val rpc = new Rpc(new Tools(api.toInt))
      val in = new BufferedReader(new InputStreamReader(System.in, UTF_8))
      val out = new PrintWriter(new OutputStreamWriter(System.out, UTF_8), true)
      Iterator.continually(in.readLine()).takeWhile(_ != null).foreach(line =>
        rpc.message(line).foreach(value => out.println(value.noSpaces)))
    case "http" :: api :: port :: Nil =>
      startHttp(new Rpc(new Tools(api.toInt)), port.toInt)
    case _ => throw new IllegalArgumentException("Команды: stdio <порт API> или http <порт API> <порт MCP>")

private def startHttp(rpc: Rpc, port: Int): Unit =
  require(port >= 1 && port <= 65535, "Некорректный порт MCP")
  val server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32)
  val pool = Executors.newFixedThreadPool(4)
  val done = new CountDownLatch(1)
  val allowedHosts = Set(s"127.0.0.1:$port", s"localhost:$port")
  server.setExecutor(pool)
  server.createContext("/mcp", exchange => {
    def empty(code: Int): Unit = exchange.sendResponseHeaders(code, -1)
    def answer(code: Int, value: Json): Unit =
      val body = value.noSpaces.getBytes(UTF_8)
      exchange.getResponseHeaders.set("Content-Type", "application/json; charset=utf-8")
      exchange.getResponseHeaders.set("Cache-Control", "no-store")
      exchange.sendResponseHeaders(code, body.length)
      exchange.getResponseBody.write(body)
    try
      val headers = exchange.getRequestHeaders
      val host = Option(headers.getFirst("Host")).getOrElse("")
      val origin = Option(headers.getFirst("Origin"))
      if !allowedHosts.contains(host) || origin.exists(value => !allowedHosts.exists(h => value == s"http://$h")) then empty(403)
      else if exchange.getRequestURI.getPath != "/mcp" then empty(404)
      else if exchange.getRequestMethod != "POST" then
        exchange.getResponseHeaders.set("Allow", "POST")
        empty(405)
      else if Option(headers.getFirst("MCP-Protocol-Version")).exists(value => !Rpc.versions.contains(value)) then
        answer(400, Rpc.error(Json.Null, -32600, "Неподдерживаемая версия MCP"))
      else if !Option(headers.getFirst("Content-Type")).exists(_.takeWhile(_ != ';').trim == "application/json") then
        empty(415)
      else
        val body = exchange.getRequestBody.readNBytes(65537)
        if body.length > 65536 then empty(413)
        else rpc.message(new String(body, UTF_8)).fold(empty(202))(value => answer(200, value))
    finally exchange.close()
  })
  Runtime.getRuntime.addShutdownHook(new Thread(() => { server.stop(1); pool.shutdown(); done.countDown() }))
  server.start()
  System.err.println(s"http://127.0.0.1:$port/mcp")
  done.await()

private[mcp] object Rpc:
  val latest = "2025-11-25"
  val versions = Set(latest, "2025-06-18", "2025-03-26", "2024-11-05")

  def error(id: Json, code: Int, message: String): Json =
    Json.obj("jsonrpc" -> "2.0".asJson, "id" -> id,
      "error" -> Json.obj("code" -> code.asJson, "message" -> message.asJson))

private[mcp] final class Rpc(tools: Tools):
  import Rpc.*

  def message(line: String): Option[Json] =
    if line.length > 65536 then return Some(error(Json.Null, -32600, "Сообщение слишком велико"))
    parse(line) match
      case Left(_) => Some(error(Json.Null, -32700, "Неверный JSON"))
      case Right(value) => dispatch(value)

  private def dispatch(value: Json): Option[Json] =
    val request = value.hcursor
    val method = request.get[String]("method").toOption
    val id = request.downField("id").focus
    val validId = id.forall(value => value.isString || value.isNumber)
    if !request.get[String]("jsonrpc").toOption.contains("2.0") || method.isEmpty || !validId then
      Some(error(Json.Null, -32600, "Неверный запрос JSON-RPC"))
    else id.map { messageId =>
      val params = request.downField("params").focus.getOrElse(Json.obj())
      def result(value: Json): Json = Json.obj("jsonrpc" -> "2.0".asJson, "id" -> messageId, "result" -> value)
      method.get match
        case "initialize" =>
          params.hcursor.get[String]("protocolVersion").toOption.fold(
            error(messageId, -32602, "Требуется protocolVersion")
          ) { proposed =>
            result(Json.obj("protocolVersion" -> (if versions.contains(proposed) then proposed else latest).asJson,
              "capabilities" -> Json.obj("tools" -> Json.obj("listChanged" -> false.asJson)),
              "serverInfo" -> Json.obj("name" -> "habr-search".asJson, "version" -> "0.1.0".asJson)))
          }
        case "ping" => result(Json.obj())
        case "tools/list" => result(tools.catalog)
        case "tools/call" =>
          params.hcursor.get[String]("name").toOption.fold(error(messageId, -32602, "Требуется имя инструмента")) { name =>
            val args = params.hcursor.downField("arguments").focus.getOrElse(Json.obj())
            result(try toolResult(tools.call(name, args), false)
            catch
              case issue: InterruptedException =>
                Thread.currentThread().interrupt()
                toolResult(Json.obj("error" -> "Поиск прерван".asJson), true)
              case NonFatal(issue) =>
                toolResult(Json.obj("error" -> Option(issue.getMessage).getOrElse("Ошибка поиска").asJson), true))
          }
        case _ => error(messageId, -32601, "Метод не найден")
    }

  private def toolResult(data: Json, failed: Boolean): Json =
    def content(value: Json, error: Boolean): Json =
      Json.obj("content" -> Vector(Json.obj("type" -> "text".asJson, "text" -> value.noSpaces.asJson)).asJson,
        "structuredContent" -> value, "isError" -> error.asJson)
    val full = content(data, failed)
    if full.noSpaces.getBytes(UTF_8).length <= 16384 then full
    else
      val hits = data.hcursor.get[Vector[Json]]("hits").toOption.getOrElse(Vector.empty)
      hits.inits.drop(1).takeWhile(_.nonEmpty).map { shorter =>
        content(data.deepMerge(Json.obj("hits" -> shorter.asJson, "truncated" -> true.asJson)), failed)
      }.find(_.noSpaces.getBytes(UTF_8).length <= 16384)
        .getOrElse(content(Json.obj("error" -> "Ответ слишком велик. Уменьшите limit.".asJson), true))
