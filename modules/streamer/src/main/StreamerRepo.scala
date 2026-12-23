package lila.streamer

import org.apache.pekko.stream.scaladsl.Source
import play.api.libs.json.JsObject
import reactivemongo.api.bson.*
import reactivemongo.pekkostream.cursorProducer

import lila.core.id.ImageId
import lila.db.dsl.{ *, given }
import lila.memo.CacheApi.*

import Twitch.TwitchId

final class StreamerRepo(
    coll: Coll,
    cacheApi: lila.memo.CacheApi
)(using Executor, Scheduler, org.apache.pekko.stream.Materializer):

  import BsonHandlers.given

  def byId(id: Streamer.Id): Fu[Option[Streamer]] = coll.byId[Streamer](id)
  def byIds(ids: Iterable[Streamer.Id]): Fu[List[Streamer]] = coll.byIds[Streamer, Streamer.Id](ids)

  // Send the current documents to the moderation tools. Call it after every write,
  // except for the automatic ones that happen all the time: seenAt, liveAt, live video IDs.
  private def publish(ids: Streamer.Id*): Funit =
    import lila.db.JSON.given
    coll
      .list[JsObject](inIds(ids))
      .map(_.foreach(doc => lila.common.Bus.pub(lila.core.misc.streamer.StreamerUpdate(doc))))

  // demote first, so that the last published document isn't an approved one
  def delete(user: User): Funit =
    demote(user.id) >> coll.delete.one(bid(user.id)).void

  def create(u: User): Funit =
    coll.insert.one(Streamer.make(u)).void.recover(lila.db.ignoreDuplicateKey) >>
      publish(u.id.into(Streamer.Id))

  def update(streamer: Streamer): Funit =
    coll.update.one(bid(streamer.id), streamer) >> publish(streamer.id)

  def countRequests: Fu[Int] =
    coll.countSel(bdoc("approval.requested" -> true, "approval.ignored" -> false))

  private[streamer] def setSeenAt(userId: UserId): Funit =
    coll.update.one(bid(userId), set("seenAt" -> nowInstant)).void

  private[streamer] def setLangLiveNow(streams: List[Stream]): Funit =
    val update: coll.UpdateBuilder = coll.update(ordered = false)
    for
      elements <- streams.parallel: s =>
        update.element(
          q = bid(s.streamer.id),
          u = set(
            "liveAt" -> nowInstant,
            "lastStreamLang" -> s.language
          )
        )
      _ <- elements.nonEmpty.so(update.many(elements).void)
    yield ()

  private[streamer] def approvedTwitchIds(limit: Int = 1000): Fu[Seq[TwitchId]] =
    approvedIds[TwitchId]("twitch.id", limit)

  private[streamer] def approvedYoutubeIds(limit: Int = 1000): Fu[Seq[String]] =
    approvedIds[String]("youtube.channelId", limit)

  private def approvedIds[Id: BSONReader](field: String, limit: Int): Fu[Seq[Id]] =
    coll
      .aggregateOne(_.sec): framework =>
        import framework.*
        Match(bdoc(field.exists(true), "approval.granted" -> true)) -> List(
          Sort(Descending("seenAt")),
          Limit(limit),
          Group(BSONNull)("ids" -> PushField(field))
        )
      .map:
        _.so(~_.getAsOpt[Seq[Id]]("ids"))

  def approvedChannels: Source[JsObject, ?] =
    import lila.db.JSON.given
    coll
      .find(
        bdoc("approval.granted" -> true),
        bdoc("tier" -> "$approval.tier", "youtube" -> "$youtube.channelId", "twitch" -> "$twitch.id").some
      )
      .cursor[JsObject](ReadPref.sec)
      .documentSource()

  private[streamer] def approvedByChannelId(channelId: String): Fu[Option[Streamer]] =
    coll
      .find(bdoc("youtube.channelId" -> channelId, "approval.granted" -> true))
      .sort(sort.desc("seenAt"))
      .cursor[Streamer]()
      .uno

  private[streamer] def demote(userId: UserId): Funit =
    coll.update.one(
      bid(userId),
      set("approval.requested" -> false, "approval.granted" -> false)
    ) >> publish(userId.into(Streamer.Id))

  // unapprove after 6 weeks if you never streamed (was originally 1 week)
  private[streamer] def autoDemoteFakes: Funit =
    val fakes = bdoc(
      "liveAt".exists(false),
      "approval.granted" -> true,
      "approval.lastGrantedAt".lt(nowInstant.minusWeeks(6))
    )
    for
      ids <- coll.primitive[Streamer.Id](fakes, "_id")
      _ <- coll.update.one(inIds(ids), set("approval.granted" -> false, "demoted" -> true), multi = true)
      _ <- publish(ids*)
    yield ()

  private[streamer] def updateYoutubeChannels(
      tubers: List[Youtube.StreamerWithYoutube],
      results: List[Youtube.YoutubeStream]
  ): Funit =
    val bulk = coll.update(ordered = false)
    tubers
      .parallel: tuber =>
        val liveVid = results.find(_.channelId == tuber.youtube.channelId)
        bulk.element(
          q = bid(tuber.streamer.id),
          u = bdoc(
            liveVid match
              case Some(v) => set("youtube.liveVideoId" -> v.videoId) ++ unset("youtube.pubsubVideoId")
              case None => unset("youtube.liveVideoId", "youtube.pubsubVideoId")
          )
        )
      .map(bulk.many(_))

  private[streamer] def setPicture(id: Streamer.Id, picture: ImageId): Funit =
    coll.update.one(bid(id), set("picture" -> picture)) >> publish(id)

  private[streamer] def setTwitchLogin(id: Streamer.Id, login: Twitch.TwitchLogin): Funit =
    coll.update.one(bid(id), set("twitch.login" -> login)) >> publish(id)

  private[streamer] def setYoutubePubsubVideo(id: Streamer.Id, videoId: String): Funit =
    coll.update.one(bdoc("_id" -> id), set("youtube.pubsubVideoId" -> videoId)).void

  private[streamer] def unignore(userId: UserId): Funit =
    coll.updateField(bid(userId), "approval.ignored", false) >> publish(userId.into(Streamer.Id))

  private[streamer] def makeCaches =
    val selectListedApproved = bdoc("listed" -> true, "approval.granted" -> true)
    val listedIds = cacheApi.unit[Set[Streamer.Id]]("streamer.listedIds"):
      _.refreshAfterWrite(1.hour).buildAsyncTimeout(): _ =>
        coll.secondary.distinctEasy[Streamer.Id, Set]("_id", selectListedApproved)
    val candidateIds = cacheApi.unit[Set[Streamer.Id]]("streamer.candidateIds"):
      _.refreshAfterWrite(1.hour).buildAsyncTimeout(): _ =>
        coll.secondary
          .distinctEasy[Streamer.Id, Set]("_id", selectListedApproved ++ bdoc("liveAt".exists(false)))
    (listedIds, candidateIds)

  object oauth:
    private def dbKey(platform: Platform): String =
      if platform == "youtube" then "youtube" else "twitch"

    def unlink(streamer: Streamer, platform: Platform): Funit =
      coll.update.one(bid(streamer.id), unset(dbKey(platform)) ++ set("updatedAt" -> nowInstant)) >>
        publish(streamer.id)

    def linkTwitch(streamer: Streamer, tu: Streamer.Twitch): Fu[Url] =
      val clearQuery = or(bdoc("twitch.id" -> tu.id), bdoc("twitch.login" -> tu.login))
      for
        previousOwners <- coll.primitive[Streamer.Id](clearQuery, "_id")
        _ <- coll
          .update(ordered = false)
          .one(clearQuery, unset("twitch"), upsert = false, multi = true)
        _ <- coll.update
          .one(
            bid(streamer.id),
            set("twitch" -> tu, "updatedAt" -> nowInstant)
          )
        _ <- publish((streamer.id :: previousOwners).distinct*)
      yield tu.fullUrl

    def linkYoutube(streamer: Streamer, channelId: String): Fu[Url] =
      val newYoutube =
        streamer.youtube.fold(Streamer.Youtube(channelId, none, none))(_.copy(channelId = channelId))
      val clearQuery = bdoc("youtube.channelId" -> channelId)
      for
        previousOwners <- coll.primitive[Streamer.Id](clearQuery, "_id")
        _ <- coll
          .update(ordered = false)
          .one(clearQuery, unset("youtube"), upsert = false, multi = true)
        _ <- coll.update
          .one(bid(streamer.id), set("youtube" -> newYoutube, "updatedAt" -> nowInstant))
        _ <- publish((streamer.id :: previousOwners).distinct*)
      yield newYoutube.fullUrl
