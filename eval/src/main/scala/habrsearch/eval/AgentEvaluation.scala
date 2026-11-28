package habrsearch.eval

import io.circe.{Decoder, Encoder, Json}
import io.circe.parser.parse
import io.circe.syntax.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Duration
import scala.util.Using
import scala.util.control.NonFatal

private final case class AgentCase(id: String, kind: String, question: String, articles: Vector[String],
    checks: Vector[String]) derives Decoder, Encoder.AsObject

private final case class AgentRun(snapshot: String, task: AgentCase, baseline: Vector[String], reply: Option[Json],
    error: Option[String], agent_ms: Double) derives Decoder, Encoder.AsObject

private[eval] object AgentEvaluation:
  def run(port: Int, casesPath: String, output: String): Unit =
    require(port >= 1 && port <= 65535, "Некорректный порт API")
    val tasks = Evaluation.read[AgentCase](casesPath)
    require(tasks.nonEmpty && tasks.map(_.id).distinct.size == tasks.size, "Требуются уникальные задания")
    val endpoint = new Endpoint(port)
    val snapshot = endpoint.get("/v1/health").hcursor.get[String]("snapshot").toTry.get
    val previous = if Files.isRegularFile(Path.of(output)) then Evaluation.read[AgentRun](output) else Vector.empty
    require(previous.forall(row => row.snapshot == snapshot && tasks.contains(row.task)) &&
      previous.map(_.task.id).distinct.size == previous.size, "Артефакт относится к другому набору заданий или индексу")
    var rows = previous
    val completed = previous.filter(_.error.isEmpty).map(_.task.id).toSet
    tasks.filterNot(task => completed(task.id)).foreach { task =>
      val baselineResponse = endpoint.post("/v1/search", Json.obj("query" -> task.question.asJson, "mode" -> "bm25".asJson, "limit" -> 10.asJson))
      val baseline = baselineResponse.hcursor.get[Vector[Json]]("hits").toTry.get.flatMap(_.hcursor.get[String]("id").toOption)
      val start = System.nanoTime()
      val attempt = try Right(endpoint.post("/v1/agent", Json.obj("question" -> task.question.asJson)))
      catch case NonFatal(issue) => Left(Option(issue.getMessage).getOrElse("Ошибка агентного запроса"))
      rows = rows.filterNot(_.task.id == task.id) :+ AgentRun(snapshot, task, baseline, attempt.toOption, attempt.left.toOption,
        (System.nanoTime() - start) / 1e6)
      Evaluation.write(output, rows)
      println(s"${task.id}: ${rows.size}/${tasks.size}")
    }
    println(summary(rows).spaces2)

  def summarize(file: String): Unit = println(summary(Evaluation.read[AgentRun](file)).spaces2)

  private def summary(rows: Vector[AgentRun]): Json =
    def cited(run: AgentRun): Set[String] = run.reply.toVector
      .flatMap(_.hcursor.get[Vector[Json]]("evidence").getOrElse(Vector.empty))
      .flatMap(_.hcursor.get[String]("article_id").toOption).toSet
    val withSources = rows.filter(_.task.articles.nonEmpty)
    val withoutSources = rows.filter(_.task.articles.isEmpty)
    val durations = rows.filter(_.error.isEmpty).map(_.agent_ms).sorted
    val p95 = Option.when(durations.nonEmpty)(durations(math.ceil(0.95 * durations.size).toInt - 1))
    Json.obj("tasks" -> rows.size.asJson, "errors" -> rows.count(_.error.nonEmpty).asJson,
      "tasks_with_expected_sources" -> withSources.size.asJson,
      "baseline_all_sources_in_top_10" -> withSources.count(run => run.task.articles.forall(run.baseline.contains)).asJson,
      "agent_cited_all_expected_sources" -> withSources.count(run => run.task.articles.forall(cited(run))).asJson,
      "unanswerable" -> withoutSources.size.asJson,
      "unanswerable_without_citations" -> withoutSources.count(run => run.reply.nonEmpty && cited(run).isEmpty).asJson,
      "p95_agent_ms" -> p95.asJson)

  private final class Endpoint(port: Int):
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private def query(path: String): HttpRequest.Builder =
      HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(110))

    def get(path: String): Json = fetch(query(path).GET().build())
    def post(path: String, body: Json): Json =
      fetch(query(path).header("Content-Type", "application/json").POST(
        HttpRequest.BodyPublishers.ofString(body.noSpaces)).build())

    private def fetch(request: HttpRequest): Json =
      val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
      val bytes = Using.resource(response.body())(_.readNBytes(131073))
      require(bytes.length <= 131072, "Ответ API слишком велик")
      val body = parse(new String(bytes, UTF_8)).toTry.get
      require(response.statusCode() == 200, body.hcursor.get[String]("error").getOrElse(s"HTTP ${response.statusCode()}"))
      body
