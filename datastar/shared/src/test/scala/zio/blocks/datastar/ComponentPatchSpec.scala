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

object ComponentPatchSpec extends ZIOSpecDefault {

  case class EditorProps(replyId: String, initialText: String, version: Long)

  object PatchEditor extends Component[EditorProps]("reply-editor") {
    val draft    = Signal.local[String]("draft", "")
    val savedRev = Signal.local[Long]("savedRev", 0L)

    def view(props: EditorProps)(implicit scope: ComponentScope[Owner]): Dom = {
      val text = scope.bind(draft)
      div(dataBind(text))
    }
  }

  object PatchToolbar extends Component[String]("toolbar") {
    val label = Signal.local[String]("label", "tools")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(label)))
  }

  object PatchOther extends Component[String]("other") {
    val note = Signal.local[String]("note", "n")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(note)))
  }

  private val edit17Ns = "_c_reply_00002deditor_edit_00002dreply_00002d17"

  def spec = suite("ComponentPatch")(
    suite("ref.patch")(
      test("resolves the deterministic bound path for the instance") {
        val ref    = PatchEditor.ref("edit-reply-17")
        val update = ref.patch(PatchEditor.draft := "x")
        assertTrue(update.name == edit17Ns + ".draft") &&
        assertTrue(update.serialized == "\"x\"")
      },
      test("ref exposes its deterministic namespace") {
        assertTrue(PatchEditor.ref("edit-reply-17").namespace == edit17Ns)
      },
      test("patching a foreign declaration throws") {
        val ref    = PatchEditor.ref("edit-reply-17")
        val result = Try(ref.patch(PatchOther.note := "x"))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.getMessage.contains("does not belong"))
      },
      test("nested instances resolve through the full derived key") {
        val ref    = PatchToolbar.ref("shell/toolbar")
        val update = ref.patch(PatchToolbar.label := "x")
        assertTrue(update.name == "_c_toolbar_shell_00002ftoolbar.label") &&
        assertTrue(update.serialized == "\"x\"")
      }
    ),
    suite("patchComponent")(
      test("renders a patch-signals event with the deterministic bound path") {
        val result =
          DatastarEvent.patchComponent(PatchEditor.ref("edit-reply-17"), PatchEditor.draft := "x").renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"_c_reply_00002deditor_edit_00002dreply_00002d17\":{\"draft\":\"x\"}}\n" +
            "\n"
        )
      },
      test("multiple updates merge into one object") {
        val result = DatastarEvent
          .patchComponent(
            PatchEditor.ref("edit-reply-17"),
            PatchEditor.draft    := "x",
            PatchEditor.savedRev := 6L
          )
          .renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"_c_reply_00002deditor_edit_00002dreply_00002d17\":{\"draft\":\"x\",\"savedRev\":6}}\n" +
            "\n"
        )
      },
      test("targets only that instance (broadcast isolation)") {
        val result = DatastarEvent
          .patchComponent(PatchEditor.ref("edit-reply-17"), PatchEditor.draft := "x")
          .renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            s"data: signals {\"$edit17Ns\":{\"draft\":\"x\"}}\n" +
            "\n"
        )
      },
      test("exposes the addressed instance for diagnostics") {
        val fragment = DatastarEvent.patchComponent(PatchEditor.ref("edit-reply-17"), PatchEditor.draft := "x")
        assertTrue(fragment.targetTag == "reply-editor") &&
        assertTrue(fragment.targetKey == "edit-reply-17") &&
        assertTrue(fragment.targetNamespace == edit17Ns)
      },
      test("supports onlyIfMissing, eventId, and retry") {
        val result = DatastarEvent
          .patchComponent(PatchEditor.ref("edit-reply-17"), PatchEditor.draft := "x")
          .copy(
            onlyIfMissing = true,
            eventId = Maybe.present("evt-1"),
            retryMillis = Maybe.present(1000L)
          )
          .renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-signals\n" +
            "id: evt-1\n" +
            "retry: 1000\n" +
            "data: onlyIfMissing true\n" +
            "data: signals {\"_c_reply_00002deditor_edit_00002dreply_00002d17\":{\"draft\":\"x\"}}\n" +
            "\n"
        )
      },
      test("patching a foreign declaration throws") {
        val result = Try(
          DatastarEvent.patchComponent(PatchEditor.ref("edit-reply-17"), PatchOther.note := "x")
        )
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.getMessage.contains("does not belong"))
      }
    )
  )
}
