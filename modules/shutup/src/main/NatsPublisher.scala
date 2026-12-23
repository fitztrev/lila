package lila.shutup

import io.nats.client.{ Connection, ErrorListener, Message, Nats, Options }
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.concurrent.{ Executors, TimeUnit }
import play.api.ConfigLoader
import play.api.libs.json.{ JsObject, Json }

import lila.common.Json.given
import lila.core.chat.PublicSource
import lila.core.streamer.StreamerUpdate
import lila.core.team.TeamData

final private class NatsPublisher(config: NatsPublisher.Config)(using Executor):

  import NatsPublisher.*

  private lazy val logger = lila.log("nats")

  // jnats reports every failed connection attempt: log each distinct problem once a minute at most
  private val logOnce = scalalib.cache.OnceEvery[String](1.minute)
  private def warn(msg: String) = if logOnce(msg) then logger.warn(msg)

  // unconfigured (local dev by default): publish() then just logs instead of connecting
  private val enabled = config.url.nonEmpty

  // set once the first connection succeeds, and kept through later disconnects,
  // so jnats buffers publishes until it reconnects.
  // Events published before the first successful connection are dropped.
  @volatile private var connection: Option[Connection] = None
  @volatile private var closed = false

  private val errorListener = new ErrorListener:
    override def messageDiscarded(conn: Connection, msg: Message): Unit =
      lila.mon.nats.dropped("full").increment()
    override def errorOccurred(conn: Connection, error: String): Unit = warn(s"error: $error")
    override def exceptionOccurred(conn: Connection, e: Exception): Unit = warn(s"exception: ${e.getMessage}")

  private lazy val options = Options
    .builder()
    .server(config.url)
    .connectionName("lila")
    .connectionTimeout(Duration.ofSeconds(2))
    .maxReconnects(-1) // once connected, jnats reconnects forever, buffering messages in the meantime
    // moderation is out-of-band: never block the publishing thread on a full queue, drop instead
    .maxMessagesInOutgoingQueue(20_000)
    .discardMessagesWhenOutgoingQueueFull()
    .connectionListener((_, event) => logger.info(s"$event ${config.url}"))
    .errorListener(errorListener)
    .build()

  // the first connection uses our own retry loop, so that close() can stop it
  private lazy val connector = Executors.newSingleThreadScheduledExecutor: runnable =>
    val thread = Thread(runnable, "nats-connect")
    thread.setDaemon(true)
    thread

  private def connect(): Unit =
    try
      val conn = Nats.connect(options)
      synchronized:
        if closed then conn.close() else connection = conn.some
    catch
      case e: Exception =>
        warn(s"can't connect to ${config.url}: ${e.getMessage}")
        if !closed then
          try connector.schedule((() => connect()): Runnable, 5, TimeUnit.SECONDS)
          catch case _: java.util.concurrent.RejectedExecutionException => () // closed meanwhile

  if enabled then connector.execute(() => connect())

  def comm(
      userId: UserId,
      text: String,
      textType: TextType,
      source: Option[PublicSource],
      toUserId: Option[UserId],
      senderFollowsRecipient: Option[Boolean] = None,
      recipientFollowsSender: Option[Boolean] = None
  ): Unit =
    publish(subject.comms(textType)):
      Json
        .obj(
          "userId" -> userId,
          "text" -> text,
          "textType" -> textType.key,
          "sourceType" -> source.map(_.typeName),
          "sourceId" -> source.map(_.resourceId.value),
          "toUserId" -> toUserId,
          "senderFollowsRecipient" -> senderFollowsRecipient,
          "recipientFollowsSender" -> recipientFollowsSender
        )

  def signup(user: lila.core.user.User): Unit =
    publish(subject.signup)(Json.obj("userId" -> user.id, "username" -> user.username))

  // only when a free-text field changed: ratings or flag edits alone aren't published
  def profile(user: lila.core.user.User, profile: lila.core.user.Profile): Unit =
    val previous = user.profileOrDefault
    val fields = List[(String, lila.core.user.Profile => Option[String])](
      "bio" -> (_.bio),
      "realName" -> (_.realName.map(_.value)),
      "location" -> (_.location),
      "links" -> (_.links)
    )
    val changed = fields.collect { case (name, get) if get(previous) != get(profile) => name }
    if changed.nonEmpty then
      publish(subject.profile):
        Json.obj(
          "userId" -> user.id,
          "username" -> user.username,
          "marks" -> user.marks.value.map(_.key),
          "changed" -> changed,
          "flag" -> profile.flag
        ) ++ JsObject(fields.flatMap((name, get) => get(profile).map(name -> Json.toJson(_))))

  def teamCreate(team: TeamData): Unit =
    publishTeam(team, "create", by = team.userId, byMod = false, changed = none)

  // only when a text field changed; with no previous version (team re-enabled), the full text is sent
  def teamUpdate(team: TeamData, previous: Option[TeamData], by: UserId, byMod: Boolean): Unit =
    val changed = previous.map: prev =>
      teamFields.collect { case (name, get) if get(prev) != get(team) => name }
    if changed.forall(_.nonEmpty) then publishTeam(team, "update", by, byMod, changed)

  private val teamFields = List[(String, TeamData => Option[String])](
    "name" -> (_.name.some),
    "intro" -> (_.intro),
    "description" -> (_.description.value.some),
    "descPrivate" -> (_.descPrivate.map(_.value))
  )

  private def publishTeam(
      team: TeamData,
      action: String,
      by: UserId,
      byMod: Boolean,
      changed: Option[List[String]]
  ): Unit =
    publish(subject.team):
      Json.obj(
        "teamId" -> team.id,
        "action" -> action,
        "by" -> by,
        "byMod" -> byMod,
        "createdBy" -> team.userId,
        "changed" -> changed
      ) ++ JsObject(teamFields.flatMap((name, get) => get(team).map(name -> Json.toJson(_))))

  def streamer(s: StreamerUpdate): Unit =
    publish(subject.streamer):
      Json.obj(
        "userId" -> s.userId,
        "approved" -> s.approved,
        "tier" -> s.tier,
        "youtube" -> s.youtube,
        "twitch" -> s.twitch.map(t => Json.obj("id" -> t.id, "login" -> t.login))
      )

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
    val conn = synchronized:
      closed = true
      connection
    if enabled then connector.shutdownNow()
    conn.foreach: c =>
      try
        c.flush(Duration.ofSeconds(1))
        c.close()
      catch case e: Exception => logger.warn(s"close failed: ${e.getMessage}")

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
