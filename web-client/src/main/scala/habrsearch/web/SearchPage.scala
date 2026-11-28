package habrsearch.web

import org.scalajs.dom
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.timers.{SetTimeoutHandle, clearTimeout, setTimeout}

private object SearchPage:
  import Ui.*

  private val dates = Vector("date_from", "date_to", "min_rating")
  private val filters = scala.collection.mutable.Map.empty[String, js.Any]
  private var hubs = Vector.empty[String]
  private var version = 0
  private var dialogVersion = 0
  private var suggestionVersion = 0
  private var timer: Option[SetTimeoutHandle] = None
  private def query = field("query")
  private def mode = select("search-mode")
  private def status = node("status")
  private def dialog = node("details").asInstanceOf[dom.HTMLDialogElement]
  private def format(value: Data, digits: Int): String =
    value.applyDynamic("toFixed")(digits).asInstanceOf[String].replace('.', ',')
  private def currentFilters: Data = obj((filters.toVector :+ ("hubs" -> hubs.toJSArray))*)
  private def input(name: String): dom.HTMLInputElement =
    node("filters").querySelector(s"input[name='$name']").asInstanceOf[dom.HTMLInputElement]

  def start(): Unit =
    val initial = new dom.URLSearchParams(dom.window.location.search)
    query.value = Option(initial.get("q")).getOrElse("").take(512)
    val saved = Option(initial.get("mode")).getOrElse("")
    if (0 until mode.options.length).exists(i => mode.options(i).value == saved) then mode.value = saved
    node("search").addEventListener("submit", (event: dom.Event) => { event.preventDefault(); search() })
    mode.addEventListener("change", (_: dom.Event) => search())
    node("filters").addEventListener("submit", (event: dom.Event) => {
      event.preventDefault()
      dates.foreach { name =>
        val value = input(name).value
        if value.isEmpty then filters.remove(name)
        else filters(name) = if name == "min_rating" then value.toDouble else value
      }
      search()
    })
    node("toggle-filters").addEventListener("click", (_: dom.Event) => {
      val open = dom.document.querySelector(".workspace").classList.toggle("show-filters")
      node("toggle-filters").setAttribute("aria-expanded", open.toString)
    })
    dialog.addEventListener("close", (_: dom.Event) => dialogVersion += 1)
    node("parse-query").addEventListener("click", (_: dom.Event) => parse())
    node("ask-agent").addEventListener("click", (_: dom.Event) => askAgent())
    query.addEventListener("input", (_: dom.Event) => suggest())
    search()
    Option(initial.get("passage")).filter(_.matches("[A-Za-z0-9_-]{1,120}")).foreach { id =>
      dom.window.history.replaceState(null, "", s"/?passage=${escape(id)}")
      passage(id)
    }

  private def askAgent(): Unit =
    val question = query.value.trim
    if question.isEmpty then
      query.focus()
      status.textContent = "Введите вопрос для агента."
    else show("Ответ агента") {
      api("/v1/agent", Some(obj("question" -> question))).map { response =>
        val answer = el("p", text(response.answer))
        val sources = array(response.evidence)
        val steps = array(response.steps)
        val sections = Vector.newBuilder[dom.Node]
        sections += answer
        if sources.nonEmpty then
          sections += el("h3", "Источники")
          val list = el("ol")
          sources.foreach { source =>
            val id = text(source.id)
            val item = el("li")
            val reference = el("a", s"Абзац $id").asInstanceOf[dom.HTMLAnchorElement]
            reference.href = s"/?passage=${escape(id)}"
            item.appendChild(reference)
            item.appendChild(el("p", text(source.excerpt)))
            item.appendChild(link(text(source.url), "Оригинал на Хабре"))
            list.appendChild(item)
          }
          sections += list
        if steps.nonEmpty then
          sections += el("h3", "Шаги поиска")
          val list = el("ol")
          steps.foreach { step =>
            val label = if text(step.status) == "ok" then "готово" else "ошибка"
            list.appendChild(el("li", s"${text(step.tool)} · $label"))
          }
          sections += list
        sections.result()
      }
    }

  private def search(): Unit =
    version += 1
    val request = version
    val phrase = query.value.trim
    val activeMode = mode.value
    val activeFilters = currentFilters
    val params = Vector(
      Option.when(phrase.nonEmpty)(s"q=${escape(phrase)}"),
      Option.when(activeMode != "bm25")(s"mode=${escape(activeMode)}")
    ).flatten
    dom.window.history.replaceState(null, "", if params.nonEmpty then params.mkString("?", "&", "") else "/")
    renderChips()
    node("expansions").textContent = ""
    node("results-heading").textContent = if phrase.isEmpty then "Свежие статьи" else "Результаты"
    status.textContent = "Загрузка…"
    node("results").setAttribute("aria-busy", "true")
    val route = if phrase.isEmpty then "filter" else "search"
    api(s"/v1/$route", Some(obj("query" -> phrase, "filters" -> activeFilters, "mode" -> activeMode))).onComplete {
      case scala.util.Success(value) if version == request =>
        val hits = array(value.hits)
        val fallback = text(value.fallback)
        val effective = if fallback.startsWith("BM25:") then "bm25" else if fallback.startsWith("RRF:") then "hybrid" else activeMode
        replace(node("results"), hits.map(hit(_, phrase, activeFilters, effective, value.similar_available.asInstanceOf[Boolean])))
        facets("hubs", array(value.facets.hubs), true)
        facets("tags", array(value.facets.tags), false)
        node("snapshot").textContent = text(value.snapshot)
        node("expansions").textContent = array(value.expansions).map(e => s"${text(e.from)} → ${text(e.to)}").mkString(" · ")
        val shown = if hits.isEmpty then "Совпадений нет" else
          s"Показано ${hits.size} · ${format(value.timings_ms.search, 2)} мс"
        status.textContent = shown +
          (if text(value.facet_scope) == "candidates" then " · фасеты по кандидатам" else "") +
          (if fallback.nonEmpty then s" · $fallback" else "")
        node("results").removeAttribute("aria-busy")
      case scala.util.Failure(error) if version == request =>
        clear(node("results"))
        status.textContent = error.getMessage
        node("results").removeAttribute("aria-busy")
      case _ => ()
    }

  private def toggleHub(hub: String): Unit =
    hubs = if hubs.contains(hub) then hubs.filterNot(_ == hub) else hubs :+ hub
    search()

  private def facets(id: String, rows: Vector[Data], interactive: Boolean): Unit =
    val target = node(id)
    replace(target, rows.take(8).map { row =>
      val name = text(row.value)
      val item = el("li")
      val label =
        if interactive then
          val control = button(name)(toggleHub(name))
          control.setAttribute("aria-pressed", hubs.contains(name).toString)
          control.disabled = hubs.size >= 10 && !hubs.contains(name)
          control
        else el("span", name, "facet-value")
      label.appendChild(el("span", text(row.count), "count"))
      item.appendChild(label)
      item
    })
    if rows.isEmpty then target.appendChild(el("li", "—", "facet-value"))

  private def renderChips(): Unit =
    val hubButtons = hubs.map(name => button(s"$name ×")(toggleHub(name)))
    val labels = Vector("От", "До", "Рейтинг ≥")
    val manual = dates.zip(labels).flatMap { (name, label) =>
      filters.get(name).map(value => button(s"$label $value ×") {
        filters.remove(name)
        input(name).value = ""
        search()
      })
    }
    replace(node("chips"), hubButtons ++ manual)

  private def snippet(html: String, kind: String): dom.HTMLElement =
    val out = if kind == "code" then el("pre", style = "snippet code-snippet") else el("p", style = "snippet")
    val template = dom.document.createElement("template").asInstanceOf[dom.HTMLTemplateElement]
    template.innerHTML = html
    val children = template.content.childNodes
    (0 until children.length).foreach { i =>
      val child = children(i)
      val safe = if child.nodeName == "MARK" then el("mark", child.textContent)
        else dom.document.createTextNode(child.textContent)
      out.appendChild(safe)
    }
    out

  private def hit(found: Data, phrase: String, active: Data, ranking: String, similar: Boolean): dom.HTMLElement =
    val row = el("li")
    val metadata = el("p", style = "hit-meta")
    val published = el("time", text(found.published_at).take(10))
    published.setAttribute("datetime", text(found.published_at))
    metadata.appendChild(published)
    Option.when(some(found.author))(el("span", text(found.author))).foreach(metadata.appendChild(_))
    Option.when(some(found.rating))(el("span", s"Рейтинг ${text(found.rating)}")).foreach(metadata.appendChild(_))
    array(found.hubs).foreach(hub => metadata.appendChild(el("span", text(hub))))
    val title = el("h3", style = "hit-title")
    title.appendChild(link(text(found.url), text(found.title)))
    val actions = el("div", style = "hit-actions")
    if some(found.passage_id) then actions.appendChild(button("Найденный фрагмент")(showPassage(found)))
    actions.appendChild(button("Фрагменты")(showDocument(found)))
    if similar then actions.appendChild(button("Похожие")(showSimilar(found)))
    if phrase.nonEmpty then
      actions.appendChild(button("Почему этот результат") {
        show("Почему этот результат")(api("/v1/explain", Some(obj("query" -> phrase,
          "filters" -> active, "id" -> found.id, "mode" -> ranking))).map(value => Vector(el("pre", text(value.explanation)))))
      })
      val label = ranking match
        case "rerank" => "Реранкер"
        case "hybrid" | "hybrid-mmr" => "RRF"
        case "vector" => "Вектор"
        case _ => "BM25"
      actions.appendChild(el("span", s"$label ${format(found.score, if label == "RRF" then 4 else 2)}", "hit-score"))
    Vector(metadata, title, snippet(text(found.snippet), text(found.snippet_kind)), actions).foreach(row.appendChild(_))
    row

  private def show(title: String)(load: => Future[Vector[dom.Node]]): Unit =
    dialogVersion += 1
    val request = dialogVersion
    node("details-title").textContent = title
    replace(node("details-content"), Vector(el("p", "Загрузка…")))
    if !dialog.open then dialog.showModal()
    load.onComplete {
      case scala.util.Success(nodes) if dialogVersion == request => replace(node("details-content"), nodes)
      case scala.util.Failure(error) if dialogVersion == request =>
        replace(node("details-content"), Vector(el("p", error.getMessage)))
      case _ => ()
    }

  private def showPassage(found: Data): Unit =
    passage(text(found.passage_id), if some(found.passage_offset) then text(found.passage_offset) else "0")

  private def passage(id: String, offset: String = "0"): Unit =
    show("Фрагмент статьи") {
      api(s"/v1/passages/${escape(id)}?offset=${escape(offset)}").map { value =>
        val textNode = el(if text(value.kind) == "code" then "pre" else "p", text(value.text))
        Option.when(some(value.section))(el("h3", text(value.section))).toVector ++
          Vector(textNode) ++ Option.when(some(value.next_offset))(
            button("Продолжение фрагмента")(passage(id, text(value.next_offset)))
          ) ++ Vector(link(text(value.url), "Открыть на Хабре"))
      }
    }

  private def showDocument(found: Data, offset: Int = 0): Unit =
    show(text(found.title)) {
      api(s"/v1/documents/${escape(text(found.id))}?offset=$offset").map { value =>
        val rows = array(value.passages)
        val list = el("ol")
        list.setAttribute("start", (offset + 1).toString)
        rows.foreach { row =>
          val item = el("li")
          val label = Option(text(row.section)).filter(_.nonEmpty)
            .getOrElse(if text(row.kind) == "code" then "Блок кода" else "Абзац")
          item.appendChild(button(label)(passage(text(row.id))))
          list.appendChild(item)
        }
        Vector(link(text(value.url), "Открыть на Хабре"), list) ++
          Option.when(rows.isEmpty)(el("p", "Фрагментов больше нет.")) ++
          Option.when(rows.size == 30)(button("Ещё фрагменты")(showDocument(found, offset + 30)))
      }
    }

  private def showSimilar(found: Data): Unit =
    show("Похожие статьи") {
      api(s"/v1/documents/${escape(text(found.id))}/similar").map { value =>
        val rows = array(value.hits)
        if rows.isEmpty then Vector(el("p", "Похожие статьи не найдены."))
        else
          val list = el("ol", style = "similar-list")
          rows.foreach { candidate =>
            val row = el("li")
            row.appendChild(link(text(candidate.url), text(candidate.title)))
            row.appendChild(snippet(text(candidate.snippet), text(candidate.snippet_kind)))
            if some(candidate.passage_id) then row.appendChild(button("Найденный фрагмент")(showPassage(candidate)))
            list.appendChild(row)
          }
          Vector(list)
      }
    }

  private def parse(): Unit =
    val phrase = query.value.trim
    if phrase.isEmpty then return
    val control = node("parse-query").asInstanceOf[dom.HTMLButtonElement]
    control.disabled = true
    version += 1
    val request = version
    status.textContent = "Распознаю фильтры…"
    api("/v1/parse", Some(obj("query" -> phrase, "filters" -> currentFilters))).onComplete { response =>
      control.disabled = false
      if version == request && query.value.trim == phrase then response match
        case scala.util.Success(value) =>
          query.value = text(value.query)
          hubs = array(value.filters.hubs).map(text)
          dates.foreach { name =>
            val data = read(value.filters, name)
            if some(data) then
              filters(name) = data
              input(name).value = text(data)
          }
          search()
        case scala.util.Failure(error) =>
          status.textContent = error.getMessage
          node("results").removeAttribute("aria-busy")
    }

  private def suggest(): Unit =
    suggestionVersion += 1
    val request = suggestionVersion
    val prefix = query.value.trim
    val target = node("query-suggestions")
    timer.foreach(clearTimeout)
    clear(target)
    if prefix.length >= 2 && prefix.length <= 128 then
      timer = Some(setTimeout(140) {
        api(s"/v1/suggest?prefix=${escape(prefix)}").foreach { value =>
          if suggestionVersion == request then replace(target, array(value.suggestions).map { item =>
            val option = el("option")
            option.setAttribute("value", text(item))
            option
          })
        }
      })
