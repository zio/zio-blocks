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

package zio.blocks.projection

import zio.*
import zio.blocks.schema.{Modifier, Schema}
import zio.test.*

object SQLiteProjectionSecuritySpec extends ZIOSpecDefault {

  case class Widget(@Modifier.id id: String, name: String)
  object Widget {
    implicit val schema: Schema[Widget]         = Schema.derived
    implicit val entityPath: EntityPath[Widget] = EntityPath.derived
  }

  private def withTemp[A](f: (String, TransactorCache) => Task[A]): Task[A] =
    ZIO.scoped {
      for {
        tmp   <- ZIO.attempt(java.nio.file.Files.createTempFile("proj-sec", ".db"))
        path   = tmp.toAbsolutePath.toString
        cache <- TransactorCache.make()
        res   <- f(path, cache).ensuring(ZIO.succeed {
                 try java.nio.file.Files.deleteIfExists(tmp)
                 catch { case _: Throwable => () }
                 try java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(path + "-wal"))
                 catch { case _: Throwable => () }
                 try java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(path + "-shm"))
                 catch { case _: Throwable => () }
                 try java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(path + "-journal"))
                 catch { case _: Throwable => () }
               })
      } yield res
    }

  private def withStore(f: SQLiteProjectionStore[Widget] => Task[TestResult]): Task[TestResult] =
    withTemp { (path, cache) =>
      for {
        store <- SQLiteProjectionStore.make[Widget](path, cache)
        res   <- f(store)
      } yield res
    }

  def spec: Spec[TestEnvironment, Any] = suite("SQLiteProjectionSecuritySpec")(
    test("rejects entityIdField SQL injection and missing ID columns at store creation") {
      val badFields = List(
        "id = ? OR 1=1 --",
        "id\"; DROP TABLE widget; --",
        "id; DELETE FROM widget",
        "missing_column"
      )
      withTemp { (path, cache) =>
        ZIO
          .foreach(badFields) { field =>
            val ep = EntityPath[Widget]("widgets", field)
            SQLiteProjectionStore
              .make[Widget](path, cache)(using summon[Schema[Widget]], ep)
              .either
          }
          .map { results =>
            assertTrue(
              results.forall(_.isLeft),
              results.forall(_.left.exists(_.isInstanceOf[IllegalArgumentException]))
            )
          }
      }
    },
    test("binds entityId values so quote and SQL text cannot read or delete other rows") {
      withStore { store =>
        for {
          _     <- store.insert(Widget("1", "one"))
          _     <- store.insert(Widget("2", "two"))
          probe  = "1' OR '1'='1"
          found <- store.findById(probe)
          _     <- store.delete(probe)
          one   <- store.findById("1")
          two   <- store.findById("2")
        } yield assertTrue(
          found.isEmpty,
          one.contains(Widget("1", "one")),
          two.contains(Widget("2", "two"))
        )
      }
    },
    test("addColumn rejects SQL injection in sqlType and preserves rows, while accepting valid types") {
      val badTypes = List(
        "TEXT); DROP TABLE widget; --",
        "TEXT; DELETE FROM widget",
        "TEXT DEFAULT 'x'",
        "INTEGER DEFAULT 0",
        "TEXT NOT NULL",
        "TEXT CHECK (x)",
        "TEXT COLLATE NOCASE",
        "TEXT PRIMARY KEY",
        "TEXT /* comment */",
        ""
      )
      withStore { store =>
        for {
          _    <- store.insert(Widget("1", "one"))
          bad  <- ZIO.foreach(badTypes)(t => store.addColumn("extra", t).either)
          row1 <- store.findById("1")
          _    <- store.addColumn("note", "VARCHAR(255)")
          _    <- store.addColumn("amount", "DECIMAL(10, 2)")
          row2 <- store.findById("1")
        } yield assertTrue(
          bad.forall(_.isLeft),
          bad.forall(_.left.exists(_.isInstanceOf[IllegalArgumentException])),
          row1.contains(Widget("1", "one")),
          row2.contains(Widget("1", "one"))
        )
      }
    }
  )
}
