package lila.core
package streamer

import lila.core.userId.UserId

case class TwitchChannel(id: String, login: String)

// the current state, sent after any write that may change it
case class StreamerUpdate(
    userId: UserId,
    approved: Boolean,
    tier: Int,
    youtube: Option[String], // channel ID
    twitch: Option[TwitchChannel]
)
