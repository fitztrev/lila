package lila.shutup

import com.softwaremill.macwire.*
import play.api.Configuration

import lila.common.Lilakka
import lila.core.config.*

@Module
final class Env(
    appConfig: Configuration,
    relationApi: lila.core.relation.RelationApi,
    reportApi: lila.core.report.ReportApi,
    gameRepo: lila.core.game.GameRepo,
    userApi: lila.core.user.UserApi,
    db: lila.db.Db,
    shutdown: org.apache.pekko.actor.CoordinatedShutdown
)(using Executor):

  private val coll = db(CollName("shutup"))

  val analyser = Analyser

  import KafkaPublisher.given
  private val kafkaConfig = appConfig.get[KafkaPublisher.Config]("kafka")
  private val kafka = wire[KafkaPublisher]

  Lilakka.shutdown(shutdown, _.PhaseBeforeServiceUnbind, "Close Kafka moderation producer"): () =>
    fuccess(kafka.close())

  val api = wire[ShutupApi]
