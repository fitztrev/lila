package lila.nats

import com.softwaremill.macwire.Module
import play.api.Configuration

import lila.common.{ Bus, Lilakka }

@Module
final class Env(
    appConfig: Configuration,
    shutdown: org.apache.pekko.actor.CoordinatedShutdown
)(using Executor):

  private val publisher = NatsPublisher(appConfig.get[String]("nats.url"))

  Lilakka.shutdown(shutdown, _.PhaseServiceStop, "Closing the NATS connection"): () =>
    fuccess(publisher.close())

  Bus.sub[lila.core.misc.streamer.StreamerUpdate](s => publisher.streamer(s.doc))
