package lila.nats

import io.nats.client.{ Connection, ConnectionListener, ErrorListener, Message, Nats, Options }
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import play.api.libs.json.{ JsNumber, JsObject, Json }

final private class NatsPublisher(url: String)(using Executor):

  private val logOnce = scalalib.cache.OnceEvery.hashCode[String](1.minute)
  private def warn(msg: String) = if logOnce(msg) then logger.warn(msg)

  @volatile private var connection: Option[Connection] = None

  private val errorListener = new ErrorListener:
    override def messageDiscarded(conn: Connection, msg: Message): Unit =
      lila.mon.nats.dropped("full").increment()
    override def errorOccurred(conn: Connection, error: String): Unit =
      lila.mon.nats.error("server").increment()
      warn(s"error: $error")
    override def exceptionOccurred(conn: Connection, e: Exception): Unit =
      lila.mon.nats.error("client").increment()
      warn(s"exception: ${e.getMessage}")

  private val connectionListener: ConnectionListener = (conn, event) =>
    connection = conn.some
    lila.mon.nats.event(event.name.toLowerCase).increment()
    if logOnce(event.toString) then logger.info(event.toString)

  private lazy val options = Options
    .builder()
    .server(url)
    .connectionName("lila")
    .maxReconnects(-1)
    .maxMessagesInOutgoingQueue(20_000)
    .discardMessagesWhenOutgoingQueueFull()
    .connectionListener(connectionListener)
    .errorListener(errorListener)
    .build()

  if url.nonEmpty then Nats.connectAsynchronously(options, true)

  def streamer(doc: JsObject): Unit = publish("lila.streamer")(doc)

  private def publish(subject: String)(event: => JsObject): Unit =
    def payload = Json.stringify(event + ("at" -> JsNumber(nowMillis)))
    connection match
      case Some(conn) =>
        try
          conn.publish(subject, payload.getBytes(UTF_8))
          lila.mon.nats.publish(subject).increment()
        catch
          case e: Exception =>
            lila.mon.nats.dropped("failed").increment()
            warn(s"publish to $subject failed: ${e.getMessage}")
      case None =>
        logger.debug(s"[$subject] $payload")

  def monitor(): Unit =
    connection.foreach: conn =>
      lila.mon.nats.connected.update(if conn.getStatus == Connection.Status.CONNECTED then 1 else 0)
      lila.mon.nats.queueSize.update(conn.outgoingPendingMessageCount.toDouble)

  def close(): Unit =
    connection.foreach: conn =>
      try conn.flush(Duration.ofSeconds(1))
      catch case e: Exception => logger.warn(s"flush failed: ${e.getMessage}")
      finally conn.close()
