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

package zio.blocks.schema.yaml

/**
 * Reads the text of a `yaml"..."` literal in order to tell which splices are
 * inside a quoted scalar. As in `YamlReader`, a quote opens one only where a
 * node starts, so it is ordinary text inside a plain scalar, a block scalar or
 * a comment.
 *
 * Call `scan` with each literal part and `splice` after each part that is
 * followed by a splice.
 */
private[yaml] final class YamlQuoteScanner {
  private var flow       = new YamlFlowTracker
  private var quote      = '\u0000'
  private var comment    = false
  private var afterSpace = true

  // The current line
  private var column     = 0
  private var lineStart  = true
  private var textLine   = false
  private var hasContent = false

  // The current block node
  private var nodeStart   = true
  private var inTag       = false
  private var nodeColumn  = 0
  private var ownerColumn = -1
  private var plain       = false
  private var blockHeader = false

  // Lines indented more than this belong to a plain or block scalar
  private var textIndent = -1

  def scan(part: String): Unit = {
    var i = 0
    while (i < part.length) {
      val c = part.charAt(i)
      if (c == '\n') newLine()
      else {
        val isSpace = c == ' ' || c == '\t'
        if (!isSpace) startContent()
        if (quote != '\u0000') i += quoted(part, i)
        else if (!comment && !textLine) {
          if (c == '#' && afterSpace) comment = true
          else if (flow.depth > 0) flowChar(c)
          else if (isSpace) inTag = false
          else i += blockChar(part, i)
        }
        column += 1
        afterSpace = isSpace
      }
      i += 1
    }
  }

  /** Records a splice and returns whether it is inside a quoted scalar. */
  def splice(): Boolean = {
    startContent()
    val inQuotes = quote != '\u0000'
    if (!inQuotes && !comment && !textLine) {
      if (flow.depth > 0) flow.advance('_')
      else if (nodeStart) startPlain()
    }
    column += 1
    afterSpace = false
    inQuotes
  }

  private def startContent(): Unit =
    if (lineStart) {
      lineStart = false
      textLine = quote == '\u0000' && flow.depth == 0 && textIndent >= 0 && column > textIndent
    }

  private def newLine(): Unit = {
    if (quote == '\u0000') {
      if (flow.depth > 0) flow.advance('\n')
      else {
        if (hasContent && !textLine) textIndent = if (plain || blockHeader) ownerColumn else -1
        nodeStart = true
        inTag = false
        ownerColumn = -1
        plain = false
        blockHeader = false
        hasContent = false
      }
    }
    comment = false
    afterSpace = true
    column = 0
    lineStart = true
    textLine = false
  }

  // Returns the number of further characters consumed
  private def quoted(part: String, i: Int): Int = {
    val c = part.charAt(i)
    if (quote == '"' && c == '\\' && i + 1 < part.length && part.charAt(i + 1) != '\n') 1
    else if (c != quote) 0
    else if (quote == '\'' && i + 1 < part.length && part.charAt(i + 1) == '\'') 1
    else {
      quote = '\u0000'
      0
    }
  }

  private def flowChar(c: Char): Unit = {
    if (flow.opensQuote(c)) quote = c
    flow.advance(c)
  }

  // Returns the number of further characters consumed
  private def blockChar(part: String, i: Int): Int = {
    val c = part.charAt(i)
    // The end of a part is followed by a splice or ends the literal
    def endsToken(at: Int): Boolean =
      at >= part.length || part.charAt(at) == ' ' || part.charAt(at) == '\t' || part.charAt(at) == '\n'

    hasContent = true
    if (ownerColumn < 0) ownerColumn = column
    if (column == 0 && part.startsWith("---", i) && endsToken(i + 3)) {
      ownerColumn = -1
      2
    } else {
      if (c == ':' && endsToken(i + 1) && !inTag) {
        ownerColumn = if (nodeStart) column else nodeColumn
        nodeStart = true
        plain = false
      } else if (nodeStart && !inTag) {
        if ((c == '-' || c == '?') && i + 1 < part.length && endsToken(i + 1)) ownerColumn = column
        else if (c == '!' || c == '&') inTag = true
        else if (c == '"' || c == '\'') {
          quote = c
          startNode()
        } else if (c == '[' || c == '{') {
          flow = new YamlFlowTracker
          flow.advance(c)
          startNode()
        } else if (c == '|' || c == '>') {
          blockHeader = true
          comment = true
        } else startPlain()
      }
      0
    }
  }

  private def startNode(): Unit = {
    nodeColumn = column
    nodeStart = false
  }

  private def startPlain(): Unit = {
    hasContent = true
    if (ownerColumn < 0) ownerColumn = column
    startNode()
    plain = true
  }
}
