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

  import NatsPublisher.given
  private val natsConfig = appConfig.get[NatsPublisher.Config]("nats")
  private val nats = wire[NatsPublisher]

  Lilakka.shutdown(shutdown, _.PhaseBeforeServiceUnbind, "Close NATS moderation connection"): () =>
    fuccess(nats.close())

  lila.common.Bus.sub[lila.core.security.UserCreated](c => nats.signup(c.user))
  lila.common.Bus.sub[lila.core.user.ProfileUpdate](u => nats.profile(u.user, u.profile))
  lila.common.Bus.sub[lila.core.team.TeamCreate](c => nats.teamCreate(c.team))
  lila.common.Bus.sub[lila.core.team.TeamUpdate](u => nats.teamUpdate(u.team, u.previous, u.me, u.byMod))
  lila.common.Bus.sub[lila.core.streamer.StreamerUpdate](s => nats.streamer(s.doc))

  val api = wire[ShutupApi]
