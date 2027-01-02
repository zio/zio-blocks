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

package zio.blocks.sql

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.sql.{Connection, SQLException}
import java.util.concurrent.Executor
import scala.collection.mutable.ListBuffer

/**
 * A fake pooled `Connection` that records the calls which change or end it.
 * `close()` hands it back to the pool (counted by `returned`) unless it was
 * aborted first. A call named in `failing` is recorded and then throws
 * `SQLException("<name> failed")`.
 */
final class RecordingConnection(failing: Set[String] = Set.empty) {
  val calls: ListBuffer[String] = ListBuffer.empty
  var returned: Int             = 0

  private var autoCommit = true
  private var readOnly   = false
  private var isolation  = Connection.TRANSACTION_SERIALIZABLE
  private var aborted    = false

  private def call(name: String, rendered: String): Unit = {
    calls += rendered
    if (failing.contains(rendered) || failing.contains(name)) throw new SQLException(s"$rendered failed")
  }

  private val handler = new InvocationHandler {
    def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef = method.getName match {
      case "getAutoCommit" =>
        call("getAutoCommit", "getAutoCommit")
        java.lang.Boolean.valueOf(autoCommit)
      case "getTransactionIsolation" =>
        call("getTransactionIsolation", "getTransactionIsolation")
        Integer.valueOf(isolation)
      case "isReadOnly" =>
        call("isReadOnly", "isReadOnly")
        java.lang.Boolean.valueOf(readOnly)
      case "setAutoCommit" =>
        val value = args(0).asInstanceOf[java.lang.Boolean].booleanValue()
        call("setAutoCommit", s"setAutoCommit($value)")
        autoCommit = value
        null
      case "setReadOnly" =>
        val value = args(0).asInstanceOf[java.lang.Boolean].booleanValue()
        call("setReadOnly", s"setReadOnly($value)")
        readOnly = value
        null
      case "setTransactionIsolation" =>
        val value = args(0).asInstanceOf[java.lang.Integer].intValue()
        call("setTransactionIsolation", s"setTransactionIsolation($value)")
        isolation = value
        null
      case "commit" | "rollback" =>
        call(method.getName, method.getName)
        null
      case "abort" =>
        call("abort", "abort")
        args(0).asInstanceOf[Executor].execute(() => aborted = true)
        null
      case "close" =>
        call("close", "close")
        if (!aborted) returned += 1
        null
      case "isWrapperFor" => java.lang.Boolean.FALSE
      case other          => throw new UnsupportedOperationException(other)
    }
  }

  val connection: Connection =
    Proxy
      .newProxyInstance(getClass.getClassLoader, Array(classOf[Connection]), handler)
      .asInstanceOf[Connection]

  /** The calls made from the first call named `name` on. */
  def callsFrom(name: String): List[String] = calls.toList.dropWhile(_ != name)

  def count(name: String): Int = calls.count(_ == name)
}
