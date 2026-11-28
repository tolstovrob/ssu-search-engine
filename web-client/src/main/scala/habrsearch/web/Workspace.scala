package habrsearch.web

import org.scalajs.dom
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*

@main def workspace(): Unit =
  if dom.document.getElementById("search") != null then SearchPage.start()
  else if dom.document.getElementById("task") != null then EvaluationPages.review()
  else if dom.document.getElementById("report") != null then EvaluationPages.metrics()

private object Ui:
  type Data = js.Dynamic

  def node(id: String): dom.HTMLElement = dom.document.getElementById(id).asInstanceOf[dom.HTMLElement]
  def field(id: String): dom.HTMLInputElement = node(id).asInstanceOf[dom.HTMLInputElement]
  def select(id: String): dom.HTMLSelectElement = node(id).asInstanceOf[dom.HTMLSelectElement]
  def read(value: Data, key: String): Data = value.selectDynamic(key)
  def some(value: Data): Boolean = value != null && !js.isUndefined(value)
  def text(value: Data): String = if some(value) then value.toString else ""
  def array(value: Data): Vector[Data] =
    if some(value) then value.asInstanceOf[js.Array[Data]].toVector else Vector.empty
  def obj(values: (String, js.Any)*): Data = js.Dynamic.literal(values*)
  def el(tag: String, label: String = "", style: String = ""): dom.HTMLElement =
    val out = dom.document.createElement(tag).asInstanceOf[dom.HTMLElement]
    out.textContent = label
    if style.nonEmpty then out.className = style
    out
  def hide(element: dom.Element, hidden: Boolean): Unit =
    if hidden then element.setAttribute("hidden", "") else element.removeAttribute("hidden")
  def clear(element: dom.Node): Unit =
    while element.firstChild != null do element.removeChild(element.firstChild)
  def replace(element: dom.Node, items: Iterable[dom.Node]): Unit =
    clear(element)
    items.foreach(element.appendChild(_))
  def button(label: String)(action: => Unit): dom.HTMLButtonElement =
    val out = el("button", label).asInstanceOf[dom.HTMLButtonElement]
    out.`type` = "button"
    out.addEventListener("click", (_: dom.Event) => action)
    out
  def link(url: String, label: String): dom.HTMLAnchorElement =
    val out = el("a", label).asInstanceOf[dom.HTMLAnchorElement]
    if url.startsWith("https://habr.com/") then out.href = url
    out
  def escape(value: String): String = js.URIUtils.encodeURIComponent(value)
  def api(path: String, payload: Option[Data] = None): Future[Data] =
    val response = payload.fold(dom.fetch(path)) { payloadData =>
      val requestHeaders = new dom.Headers()
      requestHeaders.set("Content-Type", "application/json")
      dom.fetch(path, new dom.RequestInit:
        method = dom.HttpMethod.POST
        this.headers = requestHeaders
        this.body = js.JSON.stringify(payloadData)
      )
    }
    response.toFuture.flatMap(r => r.json().toFuture.map { raw =>
      val value = raw.asInstanceOf[Data]
      if !r.ok then throw new IllegalStateException(Option(text(value.error)).filter(_.nonEmpty).getOrElse("Ошибка сервера"))
      value
    })
