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
 * Follows the structure of a flow collection far enough to tell whether a quote
 * starts a quoted scalar or is ordinary text inside a plain one.
 */
private[yaml] final class YamlFlowTracker {
  // '[' for a sequence, 'k' for a mapping before its ':', 'v' for one after it
  private var frames: List[Char] = Nil
  private var nodeStart          = true
  private var inTag              = false
  var depth: Int                 = 0

  def opensQuote(c: Char): Boolean = nodeStart && (c == '"' || c == '\'')

  def advance(c: Char): Unit = c match {
    case '[' | '{' =>
      frames = (if (c == '[') '[' else 'k') :: frames
      depth += 1
      startNode()
    case ']' | '}' =>
      frames = frames.drop(1)
      depth -= 1
      nodeStart = false
      inTag = false
    case ',' =>
      if (frames.headOption.contains('v')) frames = 'k' :: frames.tail
      startNode()
    case ':' if frames.headOption.contains('k') =>
      frames = 'v' :: frames.tail
      startNode()
    case ' ' | '\t' | '\n' => inTag = false
    case '!' if nodeStart  => inTag = true
    case _                 => if (!inTag) nodeStart = false
  }

  private def startNode(): Unit = {
    nodeStart = true
    inTag = false
  }
}
