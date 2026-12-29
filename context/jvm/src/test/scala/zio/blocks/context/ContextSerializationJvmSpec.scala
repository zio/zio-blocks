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

package zio.blocks.context

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream, ObjectStreamClass}
import zio.test._

object ContextSerializationJvmSpec extends ZIOSpecDefault {

  private def roundTrip[A](value: A): A = {
    val bytes = new ByteArrayOutputStream()
    val out   = new ObjectOutputStream(bytes)
    try out.writeObject(value)
    finally out.close()
    val in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray)) {
      override protected def resolveClass(desc: ObjectStreamClass): Class[?] =
        try Class.forName(desc.getName, false, Thread.currentThread().getContextClassLoader)
        catch { case _: ClassNotFoundException => super.resolveClass(desc) }
    }
    try in.readObject().asInstanceOf[A]
    finally in.close()
  }

  final case class Config(port: Int)
  trait Logger
  final case class ConsoleLogger(name: String) extends Logger

  def spec = suite("Context Java serialization")(
    test("round-trips a context and serves lookups after deserialization") {
      val ctx        = Context(Config(8080), ConsoleLogger("app"))
      val restored   = roundTrip(ctx)
      val restoredId = restored.get[Config]
      val logger     = restored.get[Logger]
      assertTrue(
        restored.size == 2,
        restoredId == Config(8080),
        logger == ConsoleLogger("app")
      )
    }
  )
}
