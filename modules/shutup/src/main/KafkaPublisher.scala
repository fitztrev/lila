package lila.shutup

import java.time.Duration
import java.util.Properties
import org.apache.kafka.clients.producer.{ KafkaProducer, ProducerConfig, ProducerRecord }
import org.apache.kafka.common.serialization.StringSerializer
import play.api.ConfigLoader
import play.api.libs.json.Json

import lila.common.Json.given
import lila.core.chat.PublicSource

final private class KafkaPublisher(config: KafkaPublisher.Config):

  private lazy val logger = lila.log("kafka")

  // None when unconfigured (local dev by default): publish() then just logs instead of connecting
  private val producer: Option[KafkaProducer[String, String]] =
    Option.when(config.bootstrapServers.nonEmpty):
      val props = Properties()
      props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, config.bootstrapServers)
      props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, classOf[StringSerializer].getName)
      props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, classOf[StringSerializer].getName)
      props.put(ProducerConfig.ACKS_CONFIG, "1")
      // moderation is out-of-band: a slow/unreachable broker must never delay a chat send
      props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "1000")
      props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "2000")
      props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "5000")
      props.put(ProducerConfig.RETRIES_CONFIG, "0")
      KafkaProducer[String, String](props)

  def publish(
      topic: String,
      userId: UserId,
      text: String,
      textType: TextType,
      source: Option[PublicSource],
      toUserId: Option[UserId]
  ): Unit =
    val event = ModerationEvent(userId, text, textType, source, toUserId)
    producer match
      case None => logger.debug(s"[$topic] $event")
      case Some(p) =>
        val record = ProducerRecord[String, String](
          topic,
          userId.value, // key by author so one user's messages keep their order
          Json.stringify(event.json)
        )
        p.send(
          record,
          (_, ex) => Option(ex).foreach(e => logger.warn(s"publish to $topic failed: ${e.getMessage}"))
        )

  def close(): Unit = producer.foreach(_.close(Duration.ofSeconds(2)))

private object KafkaPublisher:

  case class Config(bootstrapServers: String)

  import lila.common.autoconfig.*
  given ConfigLoader[Config] = AutoConfig.loader[Config]

private case class ModerationEvent(
    userId: UserId,
    text: String,
    textType: TextType,
    source: Option[PublicSource],
    toUserId: Option[UserId]
):
  def json = Json.obj(
    "userId" -> userId,
    "text" -> text,
    "textType" -> textType.key,
    "textTypeName" -> textType.name,
    "sourceType" -> source.map(_.typeName),
    "sourceId" -> source.map(_.resourceId.value),
    "toUserId" -> toUserId,
    "at" -> nowInstant.toEpochMilli
  )

  override def toString = s"[$textType] $userId: $text"
