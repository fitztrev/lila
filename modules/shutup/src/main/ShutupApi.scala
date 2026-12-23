package lila.shutup

import reactivemongo.api.bson.*

import lila.core.chat.PublicSource
import lila.core.shutup.PublicLine
import lila.db.dsl.{ *, given }

final class ShutupApi(
    coll: Coll,
    gameRepo: lila.core.game.GameRepo,
    userApi: lila.core.user.UserApi,
    relationApi: lila.core.relation.RelationApi,
    reportApi: lila.core.report.ReportApi,
    nats: NatsPublisher
)(using Executor)
    extends lila.core.shutup.ShutupApi:

  private given BSONDocumentHandler[UserRecord] = Macros.handler
  import lila.shutup.PublicLine.given

  lila.common.Bus.sub[lila.core.user.UserDelete]: del =>
    coll.delete.one(bid(del.id))

  def getPublicLines(userId: UserId): Fu[List[PublicLine]] =
    coll
      .find(bid(userId), bdoc("pub" -> 1).some)
      .one[Bdoc]
      .map:
        ~_.flatMap(_.getAsOpt[List[PublicLine]]("pub"))

  def teamForumMessage(userId: UserId, text: String) =
    publishAndRecord(userId, text, TextType.TeamForumMessage, none)

  def publicText(userId: UserId, text: String, source: PublicSource) =
    publishAndRecord(userId, text, TextType.of(source), source.some)

  private def publishAndRecord(
      userId: UserId,
      text: String,
      textType: TextType,
      source: Option[PublicSource]
  ): Funit =
    for
      marks <- userApi.getMarks(userId)
      _ = nats.comm(userId, marks, text, textType, source)
      _ <- marks.troll.not.so(record(userId, text, textType, source))
    yield ()

  def privateChat(chatId: String, userId: UserId, text: String) =
    for
      ((source, userIds), marks) <- gameRepo
        .getSourceAndUserIds(GameId(chatId))
        .zip(userApi.getMarks(userId))
      toUserId = userIds.find(userId !=)
      _ = nats.comm(userId, marks, text, TextType.PrivateChat, toUserId = toUserId)
      isChallenge = source.has(lila.core.game.Source.Friend)
      ignore <-
        if marks.troll || isChallenge then fuTrue
        else toUserId.so(relationApi.fetchFollows(_, userId))
      _ <- ignore.not.so(record(userId, text, TextType.PrivateChat, none))
    yield ()

  def privateMessage(
      userId: UserId,
      toUserId: UserId,
      text: String,
      verdict: String,
      multi: Boolean,
      analyse: Boolean
  ) =
    for
      (rels, marks) <- relationApi.fetchRelations(userId, toUserId).zip(userApi.getMarks(userId))
      _ = nats.comm(
        userId,
        marks,
        text,
        TextType.PrivateMessage,
        toUserId = toUserId.some,
        relations = rels.some,
        verdict = verdict.some,
        multi = multi
      )
      ignore = !analyse || marks.troll || rels.in.exists(_.isFollow)
      _ <- ignore.not.so(record(userId, text, TextType.PrivateMessage, none))
    yield ()

  private def record(
      userId: UserId,
      text: String,
      textType: TextType,
      source: Option[PublicSource]
  ): Funit =
    for
      analysed <- Analyser(text).removeEngineIfBot(userApi.isBot(userId))
      pushPublicLine = source.ifTrue(analysed.badWords.nonEmpty).so { source =>
        bdoc(
          "pub" -> bdoc(
            "$each" -> List(lila.shutup.PublicLine.make(text, source)),
            "$slice" -> -20
          )
        )
      }
      res <- coll.findAndUpdateSimplified[UserRecord](
        selector = bid(userId),
        update = push:
          bdoc(
            textType.key -> bdoc(
              "$each" -> List(BSONDouble(analysed.ratio)),
              "$slice" -> -textType.rotation
            )
          ) ++ pushPublicLine
        ,
        fetchNewObject = true,
        upsert = true
      )
      _ <- res match
        case None => fufail(s"can't find user record for $userId")
        case Some(userRecord) => legiferate(userRecord, analysed)
    yield ()

  private def legiferate(userRecord: UserRecord, analysed: TextAnalysis): Funit =
    (analysed.critical || userRecord.reports.exists(_.unacceptable)).so:
      val text = analysed.critical.so("Critical comm alert\n") ++ {
        val repText = reportText(userRecord)
        if repText.isEmpty then analysed.badWords.mkString(", ") else repText
      }
      for
        _ <- reportApi.autoCommReport(userRecord.userId, text, analysed.critical)
        _ <- coll.update.one(
          bid(userRecord.userId),
          unset(TextType.values.map(_.key))
        )
      yield ()

  private def reportText(userRecord: UserRecord) =
    userRecord.reports
      .collect:
        case r if r.unacceptable =>
          s"${r.textType.name}: ${r.nbBad} dubious (out of ${r.ratios.size})"
      .mkString("\n")
