package lila.nats

import com.softwaremill.macwire.Module
import play.api.Configuration

import lila.common.{ Bus, Lilakka }

@Module
final class Env(
    appConfig: Configuration,
    shutdown: org.apache.pekko.actor.CoordinatedShutdown
)(using ec: Executor, scheduler: Scheduler):

  private val publisher = NatsPublisher(appConfig.get[String]("nats.url"))

  scheduler.scheduleWithFixedDelay(10.seconds, 10.seconds): () =>
    publisher.monitor()

  Lilakka.shutdown(shutdown, _.PhaseServiceStop, "Closing the NATS connection"): () =>
    fuccess(publisher.close())

  Bus.sub[lila.core.misc.streamer.StreamerUpdate](s => publisher.streamer(s.doc))
