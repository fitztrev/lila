package lila.nats

import io.nats.client.{ Connection, ConnectionListener, ErrorListener, Message, Nats, Options }
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import play.api.ConfigLoader
import play.api.libs.json.{ JsObject, Json }

final private class NatsPublisher(config: NatsPublisher.Config)(using Executor):

  import NatsPublisher.*

  private lazy val logger = lila.log("nats")

  private val logOnce = scalalib.cache.OnceEvery.hashCode[String](1.minute)
  private def warn(msg: String) = if logOnce(msg) then logger.warn(msg)

  private val enabled = config.url.nonEmpty

  @volatile private var connection: Option[Connection] = None

  private val errorListener = new ErrorListener:
    override def messageDiscarded(conn: Connection, msg: Message): Unit =
      lila.mon.nats.dropped("full").increment()
    override def errorOccurred(conn: Connection, error: String): Unit = warn(s"error: $error")
    override def exceptionOccurred(conn: Connection, e: Exception): Unit = warn(s"exception: ${e.getMessage}")

  private val connectionListener: ConnectionListener = (conn, event) =>
    connection = conn.some
    if logOnce(event.toString) then logger.info(s"$event ${config.url}")

  private lazy val options = Options
    .builder()
    .server(config.url)
    .connectionName("lila")
    .connectionTimeout(Duration.ofSeconds(2))
    .maxReconnects(-1)
    .maxMessagesInOutgoingQueue(20_000)
    .discardMessagesWhenOutgoingQueueFull()
    .connectionListener(connectionListener)
    .errorListener(errorListener)
    .build()

  if enabled then Nats.connectAsynchronously(options, true)

  def streamer(doc: JsObject): Unit = publish(subject.streamer)(doc)

  private def publish(subject: String)(event: => JsObject): Unit =
    def payload = Json.stringify(event + ("at" -> Json.toJson(nowInstant.toEpochMilli)))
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
        if enabled then lila.mon.nats.dropped("offline").increment()
        if logger.isDebugEnabled then logger.debug(s"[$subject] $payload")

  def close(): Unit =
    connection.foreach: conn =>
      try conn.flush(Duration.ofSeconds(1))
      catch case e: Exception => logger.warn(s"flush failed: ${e.getMessage}")
      finally conn.close()

private object NatsPublisher:

  object subject:
    val streamer = "lila.streamer"

  case class Config(url: String)

  import lila.common.autoconfig.*
  given ConfigLoader[Config] = AutoConfig.loader[Config]
