package habrsearch.web

import org.scalajs.dom
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

private object EvaluationPages:
  import Ui.*

  private val storage = "habr-search-judge"
  private def judgeField = field("judge")
  private def status = node("status")

  private def setupJudge(): Unit =
    judgeField.value = Option(dom.window.localStorage.getItem(storage)).getOrElse("local")
  private def judge(): String =
    val name = judgeField.value
    dom.window.localStorage.setItem(storage, name)
    name
  private def form(action: => Unit): Unit =
    node("judge-form").addEventListener("submit", (event: dom.Event) => { event.preventDefault(); action })

  def review(): Unit =
    setupJudge()
    new ReviewPage().start()

  private final class ReviewPage:
    private case class Task(value: Data, user: String)
    private var current: Option[Task] = None
    private var version = 0
    private var excerptVersion = 0
    private val grades = node("grades").asInstanceOf[dom.HTMLFieldSetElement]
    private val more = node("more").asInstanceOf[dom.HTMLButtonElement]

    def start(): Unit =
      form(next())
      node("defer").addEventListener("click", (_: dom.Event) => current.foreach(task => next(text(task.value.next_offset).toInt)))
      val choices = grades.querySelectorAll("button[value]")
      (0 until choices.length).foreach { i =>
        val choice = choices(i).asInstanceOf[dom.HTMLButtonElement]
        choice.addEventListener("click", (_: dom.Event) => current.foreach(record(_, choice.value.toInt)))
      }
      next()

    private def next(offset: Int = 0): Unit =
      version += 1
      val request = version
      val user = judge()
      status.textContent = "Загрузка…"
      grades.disabled = true
      api(s"/v1/eval/next?judge=${escape(user)}&offset=$offset").onComplete { result =>
        if request == version then
          grades.disabled = false
          result match
            case scala.util.Success(value) =>
              current = Option.when(some(value.task))(Task(value.task, user))
              hide(node("task"), current.isEmpty)
              status.textContent = (if current.isEmpty then "Очередь завершена · " else "Размечено ") +
                s"${text(value.reviewed)} из ${text(value.total)}"
              current.foreach(render)
            case scala.util.Failure(error) =>
              current = None
              hide(node("task"), true)
              status.textContent = error.getMessage
      }

    private def record(task: Task, grade: Int): Unit =
      grades.disabled = true
      val versionAtSave = version
      api("/v1/eval/judgments", Some(obj("judge" -> task.user, "query_id" -> task.value.query_id,
        "article_id" -> task.value.article.id, "grade" -> grade))).onComplete { result =>
        if versionAtSave == version then result match
          case scala.util.Success(_) => next(text(task.value.next_offset).toInt)
          case scala.util.Failure(error) =>
            status.textContent = error.getMessage
            grades.disabled = false
      }

    private def render(task: Task): Unit =
      val article = task.value.article
      node("task-query").textContent = text(task.value.query)
      node("article-title").textContent = text(article.title)
      node("article-meta").textContent = (Vector(text(article.author), text(article.published_at).take(10)) ++
        array(article.hubs).map(text)).filter(_.nonEmpty).mkString(" · ")
      val url = text(article.url)
      val original = node("article-url")
      if url.startsWith("https://habr.com/") then original.setAttribute("href", url)
      else original.removeAttribute("href")
      hide(node("excerpt"), true)
      clear(node("references"))
      val passages = array(article.passages)
      references(task, passages, 0)
      passages.find(row => text(row.kind) != "code").foreach(excerpt(task, _))

    private def excerpt(task: Task, row: Data): Unit =
      excerptVersion += 1
      val request = excerptVersion
      val target = node("excerpt")
      hide(target, false)
      target.className = if text(row.kind) == "code" then "code" else ""
      target.textContent = "Загрузка…"
      api(s"/v1/passages/${escape(text(row.id))}").onComplete { result =>
        if current.contains(task) && excerptVersion == request then
          target.textContent = result.fold(_.getMessage, value => text(value.text))
      }

    private def references(task: Task, passages: Vector[Data], offset: Int): Unit =
      passages.foreach { row =>
        val item = el("li")
        val label = Option(text(row.section)).filter(_.nonEmpty)
          .getOrElse(if text(row.kind) == "code" then "Блок кода" else "Абзац")
        item.appendChild(button(label)(excerpt(task, row)))
        node("references").appendChild(item)
      }
      hide(more, passages.size < 30)
      more.onclick = (_: dom.MouseEvent) =>
        more.disabled = true
        val nextOffset = offset + passages.size
        val id = escape(text(task.value.article.id))
        api(s"/v1/documents/$id?offset=$nextOffset").onComplete { result =>
          more.disabled = false
          if current.contains(task) then result match
            case scala.util.Success(value) => references(task, array(value.passages), nextOffset)
            case scala.util.Failure(error) => status.textContent = error.getMessage
        }

  def metrics(): Unit =
    setupJudge()
    val chooseRun = select("run")
    val grouping = select("grouping")
    val labels = Map("all" -> "Все запросы", "dev" -> "Dev", "test" -> "Test", "translit" -> "Транслит",
      "code" -> "Код", "typo" -> "Опечатки", "natural" -> "Естественная речь", "fact" -> "Факты")
    val keys = Vector("queries", "judged_at_10", "p_at_10", "mrr_at_10", "ndcg_at_10",
      "pooled_recall_at_50", "p50_ms", "p95_ms")
    var report: Option[Data] = None
    var version = 0
    def render(): Unit =
      val results = report.map(value => read(value.metrics, grouping.value)).filter(some)
      val rows = results.toVector.flatMap { group =>
        scala.scalajs.js.Object.keys(group.asInstanceOf[scala.scalajs.js.Object]).toVector.sorted.map { name =>
          val row = el("tr")
          val title = el("th", labels.getOrElse(name, name))
          title.setAttribute("scope", "row")
          row.appendChild(title)
          keys.foreach { key =>
            val value = read(read(group, name), key)
            val formatted = if some(value) then
              val number = value.asInstanceOf[Double]
              (math.round(number * 1000) / 1000.0).toString.stripSuffix(".0").replace('.', ',')
            else "—"
            row.appendChild(el("td", formatted))
          }
          row
        }
      }
      replace(node("rows"), rows)
      hide(node("report"), rows.isEmpty)
    def load(): Unit =
      version += 1
      val request = version
      status.textContent = "Загрузка…"
      val run = if chooseRun.value.isEmpty then "" else s"&run_id=${escape(chooseRun.value)}"
      api(s"/v1/metrics?judge=${escape(judge())}$run").onComplete { result =>
        if version == request then
          result match
            case scala.util.Success(value) =>
              report = Option.when(some(value.metrics))(value)
              replace(chooseRun, array(value.runs).map { item =>
                val option = el("option", text(item)).asInstanceOf[dom.HTMLOptionElement]
                option.value = text(item)
                option.selected = text(item) == text(value.run_id)
                option
              })
              status.textContent =
                if some(value.run_id) then s"Оценок этого судьи: ${text(value.judgments)}. Качество считается по доступной разметке."
                else "При запуске сервера укажите хотя бы один прогон."
            case scala.util.Failure(error) =>
              report = None
              status.textContent = error.getMessage
          render()
      }
    form(load())
    chooseRun.addEventListener("change", (_: dom.Event) => load())
    grouping.addEventListener("change", (_: dom.Event) => render())
    load()
