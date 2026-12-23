package lila.nats

import com.softwaremill.macwire.*
import play.api.Configuration

import lila.common.{ Bus, Lilakka }

@Module
final class Env(
    appConfig: Configuration,
    shutdown: org.apache.pekko.actor.CoordinatedShutdown
)(using Executor):

  import NatsPublisher.given
  private val config = appConfig.get[NatsPublisher.Config]("nats")
  private val publisher = wire[NatsPublisher]

  Lilakka.shutdown(shutdown, _.PhaseBeforeServiceUnbind, "Closing the NATS connection"): () =>
    fuccess(publisher.close())

  Bus.sub[lila.core.misc.streamer.StreamerUpdate](s => publisher.streamer(s.doc))
