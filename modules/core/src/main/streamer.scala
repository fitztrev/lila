package lila.core
package streamer

import play.api.libs.json.JsObject

// the streamer's database document, sent after it was changed
case class StreamerUpdate(doc: JsObject)
