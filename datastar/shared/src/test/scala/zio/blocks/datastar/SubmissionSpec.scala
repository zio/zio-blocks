/*
 * Copyright 2024-2026 John A. De Goes and the ZIO Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package zio.http.datastar

import scala.util.Try
import zio.blocks.html.{dataAttr => _, _}
import zio.blocks.maybe.Maybe
import zio.test._

object SubmissionSpec extends ZIOSpecDefault {

  object SubmitEditor extends Component[String]("reply-editor") {
    val draft    = Signal.local[String]("draft", "")
    val savedRev = Signal.local[Long]("savedRev", 0L)
    val error    = Signal.local[String]("error", "")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(draft)))
  }

  private val edit17Ns = "_c_reply_00002deditor_edit_00002dreply_00002d17"
  private val ref      = SubmitEditor.ref("edit-reply-17")

  private val confirmedSignals =
    "{\"_c_reply_00002deditor_edit_00002dreply_00002d17\":{\"savedRev\":6,\"error\":\"\"}}"

  private def acceptPayload =
    ref.patch(SubmitEditor.savedRev := 6L) +: Seq(ref.patch(SubmitEditor.error := ""))

  def spec = suite("Submission")(
    suite("envelope validation")(
      test("empty mount token is rejected") {
        assertTrue(Try(Submission("", "req-1", 0L)).isFailure)
      },
      test("empty request ID is rejected") {
        assertTrue(Try(Submission("tab-1", "", 0L)).isFailure)
      },
      test("negative generation is rejected") {
        assertTrue(Try(Submission("tab-1", "req-1", -1L)).isFailure)
      },
      test("mounting an empty token is rejected") {
        assertTrue(Try(SubmissionLedger.empty.mount("")).isFailure)
      }
    ),
    suite("accept")(
      test("renders the confirmed status patch and never the draft") {
        val submission = Submission("tab-1", "req-9", 5L)
        val result     = submission.accept(acceptPayload.head, acceptPayload.tail*).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            s"data: signals $confirmedSignals\n" +
            "\n"
        ) &&
        assertTrue(!result.contains(".draft"))
      },
      test("supports eventId and retry") {
        val submission = Submission("tab-1", "req-9", 5L)
        val result     = submission
          .accept(ref.patch(SubmitEditor.savedRev := 6L))
          .copy(eventId = Maybe.present("ack-1"), retryMillis = Maybe.present(2000L))
          .renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "id: ack-1\n" +
            "retry: 2000\n" +
            s"data: signals {\"$edit17Ns\":{\"savedRev\":6}}\n" +
            "\n"
        )
      },
      test("fresh submission against a registered mount applies") {
        val submission = Submission("tab-1", "req-9", 5L)
        val ledger     = SubmissionLedger.empty.mount("tab-1")
        val ack        = submission.accept(acceptPayload.head, acceptPayload.tail*).resolve(ledger)
        assertTrue(ack.applied) &&
        assertTrue(ack.renderSSE == submission.accept(acceptPayload.head, acceptPayload.tail*).renderSSE) &&
        assertTrue(ack.diagnostic.contains("Accepted")) &&
        assertTrue(ack.diagnostic.contains("req-9"))
      }
    ),
    suite("reject")(
      test("renders the error status patch") {
        val submission = Submission("tab-1", "req-9", 5L)
        val result     = submission.reject(ref.patch(SubmitEditor.error := "locked")).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            s"data: signals {\"$edit17Ns\":{\"error\":\"locked\"}}\n" +
            "\n"
        )
      },
      test("fresh rejection against a registered mount applies") {
        val submission = Submission("tab-1", "req-9", 5L)
        val ledger     = SubmissionLedger.empty.mount("tab-1")
        val ack        = submission.reject(ref.patch(SubmitEditor.error := "locked")).resolve(ledger)
        assertTrue(ack.applied) &&
        assertTrue(ack.diagnostic.contains("Rejected")) &&
        assertTrue(ack.renderSSE == submission.reject(ref.patch(SubmitEditor.error := "locked")).renderSSE)
      },
      test("stale rejection drops without writing") {
        val ledger = SubmissionLedger.empty.mount("tab-1").record(Submission("tab-1", "req-6", 6L))
        val ack    = Submission("tab-1", "req-5", 5L)
          .reject(ref.patch(SubmitEditor.error := "late"))
          .resolve(ledger)
        assertTrue(!ack.applied) &&
        assertTrue(ack.renderSSE == "") &&
        assertTrue(ack.diagnostic.contains("stale"))
      }
    ),
    suite("generation guard")(
      test("submit-then-type does not wipe the newer draft") {
        val ledger0 = SubmissionLedger.empty.mount("tab-1")
        val newer   = Submission("tab-1", "req-6", 6L)
        val ackNew  = newer.accept(ref.patch(SubmitEditor.savedRev := 6L)).resolve(ledger0)
        val ledger1 = ledger0.record(newer)
        val stale   = Submission("tab-1", "req-5", 5L)
        val ackOld  = stale.accept(ref.patch(SubmitEditor.draft := "typed-over")).resolve(ledger1)
        assertTrue(ackNew.applied) &&
        assertTrue(!ackOld.applied) &&
        assertTrue(ackOld.renderSSE == "") &&
        assertTrue(ackOld.diagnostic.contains("stale")) &&
        assertTrue(ackOld.diagnostic.contains("5")) &&
        assertTrue(ackOld.diagnostic.contains("6"))
      },
      test("equal generation still applies") {
        val ledger = SubmissionLedger.empty.mount("tab-1").record(Submission("tab-1", "req-6", 6L))
        val ack    = Submission("tab-1", "req-7", 6L)
          .accept(ref.patch(SubmitEditor.savedRev := 6L))
          .resolve(ledger)
        assertTrue(ack.applied)
      }
    ),
    suite("idempotent tab-bound semantics")(
      test("duplicate delivery replays the identical patch") {
        val submission = Submission("tab-1", "req-9", 5L)
        val builder    = submission.accept(acceptPayload.head, acceptPayload.tail*)
        val ledger0    = SubmissionLedger.empty.mount("tab-1")
        val first      = builder.resolve(ledger0)
        val second     = builder.resolve(ledger0.record(submission))
        assertTrue(first.applied) &&
        assertTrue(second.applied) &&
        assertTrue(second.renderSSE == first.renderSSE) &&
        assertTrue(second.diagnostic.contains("duplicate"))
      },
      test("recording auto-registers an unmounted tab") {
        val submission = Submission("tab-9", "req-1", 0L)
        val ledger     = SubmissionLedger.empty.record(submission)
        val replay     =
          submission.accept(ref.patch(SubmitEditor.savedRev := 1L)).resolve(ledger)
        assertTrue(replay.applied) &&
        assertTrue(replay.diagnostic.contains("duplicate"))
      },
      test("same request ID in different tabs applies independently") {
        val ledger = SubmissionLedger.empty.mount("tab-1").mount("tab-2")
        val first  = Submission("tab-1", "req-9", 5L)
          .accept(ref.patch(SubmitEditor.savedRev := 6L))
          .resolve(ledger)
        val second = Submission("tab-2", "req-9", 5L)
          .accept(ref.patch(SubmitEditor.savedRev := 6L))
          .resolve(ledger.record(Submission("tab-1", "req-9", 5L)))
        assertTrue(first.applied) &&
        assertTrue(second.applied) &&
        assertTrue(!second.diagnostic.contains("duplicate"))
      }
    ),
    suite("missing target")(
      test("unknown mount produces a diagnostic no-write") {
        val ack = Submission("tab-gone", "req-9", 5L)
          .accept(ref.patch(SubmitEditor.savedRev := 6L))
          .resolve(SubmissionLedger.empty)
        assertTrue(!ack.applied) &&
        assertTrue(ack.renderSSE == "") &&
        assertTrue(ack.diagnostic.contains("unknown mount")) &&
        assertTrue(ack.diagnostic.contains("tab-gone"))
      },
      test("a recorded pair for an unregistered mount still drops (guard order)") {
        val ghost      = new SubmissionLedger(Map.empty, Set(("tab-ghost", "req-1")))
        val submission = Submission("tab-ghost", "req-1", 0L)
        val accepted   = submission.accept(ref.patch(SubmitEditor.savedRev := 1L)).resolve(ghost)
        val rejected   = submission.reject(ref.patch(SubmitEditor.error := "x")).resolve(ghost)
        assertTrue(!accepted.applied) &&
        assertTrue(accepted.renderSSE == "") &&
        assertTrue(accepted.diagnostic.contains("unknown mount")) &&
        assertTrue(!rejected.applied) &&
        assertTrue(rejected.renderSSE == "") &&
        assertTrue(rejected.diagnostic.contains("unknown mount"))
      }
    )
  )
}
