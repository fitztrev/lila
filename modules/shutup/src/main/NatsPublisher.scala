package lila.shutup

import io.nats.client.{ Connection, ConnectionListener, ErrorListener, Message, Nats, Options }
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import play.api.ConfigLoader
import play.api.libs.json.{ JsObject, Json }

import lila.common.Json.given
import lila.core.chat.PublicSource
import lila.core.relation.Relations
import lila.core.team.TeamData
import lila.core.user.{ Profile, User, UserMarks }

final private class NatsPublisher(config: NatsPublisher.Config)(using Executor):

  import NatsPublisher.*

  private lazy val logger = lila.log("nats")

  // jnats reports every failed connection attempt: log each distinct problem once a minute at most
  private val logOnce = scalalib.cache.OnceEvery.hashCode[String](1.minute)
  private def warn(msg: String) = if logOnce(msg) then logger.warn(msg)

  // unconfigured (local dev by default): publish() then just logs instead of connecting
  private val enabled = config.url.nonEmpty

  // handed over by the connection listener, even while the server is still unreachable.
  // jnats then buffers what we publish until it's connected.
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
    // moderation is out-of-band: never block the publishing thread on a full queue, drop instead
    .maxMessagesInOutgoingQueue(20_000)
    .discardMessagesWhenOutgoingQueueFull()
    .connectionListener(connectionListener)
    .errorListener(errorListener)
    .build()

  // keeps trying until the server is reachable
  if enabled then Nats.connectAsynchronously(options, true)

  def comm(
      userId: UserId,
      marks: UserMarks,
      text: String,
      textType: TextType,
      source: Option[PublicSource] = None,
      toUserId: Option[UserId] = None,
      relations: Option[Relations] = None, // of the sender, with the recipient
      verdict: Option[String] = None, // of the inbox security
      multi: Boolean = false // sent to many recipients
  ): Unit =
    publish(subject.comms(textType)):
      Json.obj(
        "userId" -> userId,
        "marks" -> marks.value.map(_.key),
        "text" -> text,
        "textType" -> textType.key,
        "sourceType" -> source.map(_.typeName),
        "sourceId" -> source.map(_.resourceId.value),
        "toUserId" -> toUserId,
        "senderFollowsRecipient" -> relations.map(_.out.exists(_.isFollow)),
        "recipientFollowsSender" -> relations.map(_.in.exists(_.isFollow)),
        "verdict" -> verdict,
        "multi" -> multi
      )

  def signup(user: User): Unit =
    publish(subject.signup)(Json.obj("userId" -> user.id, "username" -> user.username))

  def profile(user: User, profile: Profile): Unit =
    publish(subject.profile):
      Json.obj(
        "userId" -> user.id,
        "username" -> user.username,
        "marks" -> user.marks.value.map(_.key),
        "bio" -> profile.bio,
        "realName" -> profile.realName,
        "location" -> profile.location,
        "links" -> profile.links,
        "flag" -> profile.flag
      )

  def teamCreate(team: TeamData): Unit = publishTeam(team, "create", by = team.userId, byMod = false)

  def teamUpdate(team: TeamData, by: UserId, byMod: Boolean): Unit = publishTeam(team, "update", by, byMod)

  private def publishTeam(team: TeamData, action: String, by: UserId, byMod: Boolean): Unit =
    publish(subject.team):
      Json.obj(
        "teamId" -> team.id,
        "action" -> action,
        "by" -> by,
        "byMod" -> byMod,
        "createdBy" -> team.userId,
        "name" -> team.name,
        "intro" -> team.intro,
        "description" -> team.description,
        "descPrivate" -> team.descPrivate
      )

  def streamer(doc: JsObject): Unit = publish(subject.streamer)(doc)

  // the event is only built when it's actually sent or logged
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
    // one subject per text type, so a listener can subscribe to just the ones it needs
    def comms(textType: TextType) = s"lila.comms.${textType.key}"
    val signup = "lila.signup"
    val profile = "lila.profile"
    val team = "lila.team"
    val streamer = "lila.streamer"

  case class Config(url: String)

  import lila.common.autoconfig.*
  given ConfigLoader[Config] = AutoConfig.loader[Config]
