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
import zio.blocks.maybe.Maybe
import zio.blocks.schema.migration.Migration
import zio.blocks.schema.{Modifier, Schema, SchemaExpr}
import zio.test.*

object SQLiteMigrationShortcutSpec extends ZIOSpecDefault {

  import SchemaEvolutionSpec.{AddColumnStore, InMemEventStore}

  case class Registered(name: String, age: Int, nick: String)
  object Registered { implicit val schema: Schema[Registered] = Schema.derived[Registered] }

  // Every version of the row is called `User`, so all of them use the table `user`.
  object V1 {
    case class User(@Modifier.id id: String, name: String)
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  object WithInt {
    case class User(@Modifier.id id: String, name: String, age: Int)
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  object WithString {
    case class User(@Modifier.id id: String, name: String, nick: String)
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  object WithOption {
    case class User(@Modifier.id id: String, name: String, age: Option[Int], nick: Option[String])
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  object WithMaybe {
    case class User(@Modifier.id id: String, name: String, nick: Maybe[String])
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  object Mixed {
    case class User(@Modifier.id id: String, name: String, nick: Option[String], age: Int)
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  object WithRenamed {
    case class User(
      @Modifier.id id: String,
      name: String,
      @Modifier.rename("years") age: Option[Int],
      @Modifier.rename("nickName") nick: Option[String]
    )
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  // A one-field record in an Option is stored in the column `contact_email`, not `contact`.
  object WithRecord {
    case class Contact(email: String)
    object Contact { implicit val schema: Schema[Contact] = Schema.derived[Contact] }
    case class User(@Modifier.id id: String, name: String, contact: Option[Contact])
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  object TallyV1 {
    case class User(@Modifier.id id: String, count: Long)
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  object TallyV2 {
    case class User(@Modifier.id id: String, count: Long, note: Option[String])
    object User {
      implicit val schema: Schema[User]         = Schema.derived[User]
      implicit val entityPath: EntityPath[User] = EntityPath.derived[User]
    }
  }

  private val oldAlice = V1.User("u1", "Alice")

  // A row that no event produces: the shortcut keeps it, a full rebuild drops it.
  private val oldOrphan = V1.User("orphan", "Orphan")

  private val tempDb: ZIO[Scope, Throwable, String] =
    ZIO
      .acquireRelease(ZIO.attemptBlocking(java.nio.file.Files.createTempDirectory("shortcut")))(dir =>
        ZIO.attemptBlocking {
          dir.toFile.listFiles().foreach(_.delete())
          dir.toFile.delete()
        }.ignore
      )
      .map(_.resolve("users.db").toString)

  private def seedV1(path: String, cache: TransactorCache): Task[SQLiteProjectionStore[V1.User]] =
    for {
      store <- SQLiteProjectionStore.make[V1.User](path, cache)
      _     <- store.upsert(oldAlice)
      _     <- store.upsert(oldOrphan)
      _     <- store.updateSchemaHash(SchemaHash.compute[V1.User])
      _     <- store.updateLastProcessedSeqFor("users", 1L) // the event of `events` is already applied
    } yield store

  private val events: Task[InMemEventStore[Any]] =
    InMemEventStore.make[Any].tap(_.append("u1", Registered("Alice", 30, "Al")))

  /**
   * Stores two rows with `V1.User`, starts an engine for the new row type with
   * `migration` registered, and reads both rows back.
   */
  private def migrate[A: Schema](
    spec: Projection[A],
    migration: Migration[V1.User, A],
    lazyRebuild: Boolean = false,
    wrap: SQLiteProjectionStore[A] => ProjectionStore[A] = (store: SQLiteProjectionStore[A]) => store
  )(implicit ep: EntityPath[A]): Task[(Option[A], Option[A], Option[String])] =
    ZIO.scoped {
      for {
        cache  <- TransactorCache.make()
        path   <- tempDb
        _      <- seedV1(path, cache)
        store  <- SQLiteProjectionStore.make[A](path, cache).map(wrap)
        source <- events
        engine <- ProjectionEngine.makeWithStores(
                    List(spec),
                    Map(spec.name -> store),
                    Map("users"   -> (source: EventStore[?])),
                    cache,
                    ProjectionEngineConfig.default.copy(lazyRebuild = lazyRebuild)
                  )
        _      <- engine.registerMigration(spec, migration)
        _      <- engine.start
        alice  <- engine.query(spec, "u1")
        orphan <- engine.query(spec, "orphan")
        hash   <- store.getSchemaHash
      } yield (alice, orphan, hash)
    }

  private def users[A: Schema: EntityPath](build: (String, Registered) => A): Projection[A] =
    Projection[A]("users")
      .from("users")
      .routeToSelf
      .on[Registered]
      .insert((e, ctx) => build(ctx.entityId, e))

  private val intSpec    = users((id, e) => WithInt.User(id, e.name, e.age))
  private val stringSpec = users((id, e) => WithString.User(id, e.name, e.nick))
  private val optionSpec = users((id, e) => WithOption.User(id, e.name, Some(e.age), Some(e.nick)))
  private val maybeSpec  = users((id, e) => WithMaybe.User(id, e.name, Maybe.present(e.nick)))
  private val mixedSpec  = users((id, e) => Mixed.User(id, e.name, Some(e.nick), e.age))

  private val renamedSpec = users((id, e) => WithRenamed.User(id, e.name, Some(e.age), Some(e.nick)))
  private val recordSpec  =
    users((id, e) => WithRecord.User(id, e.name, Some(WithRecord.Contact(e.nick))))

  private val renamedMigration =
    Migration
      .newBuilder[V1.User, WithRenamed.User]
      .addField(_.age, SchemaExpr.literal(Option.empty[Int]))
      .addField(_.nick, SchemaExpr.literal(Option.empty[String]))
      .build

  private val recordMigration =
    Migration
      .newBuilder[V1.User, WithRecord.User]
      .addField(_.contact, SchemaExpr.literal(Option.empty[WithRecord.Contact]))
      .build

  private val intMigration =
    Migration.newBuilder[V1.User, WithInt.User].addField(_.age, SchemaExpr.literal(7)).build

  private val stringMigration =
    Migration.newBuilder[V1.User, WithString.User].addField(_.nick, SchemaExpr.literal("none")).build

  private val optionMigration =
    Migration
      .newBuilder[V1.User, WithOption.User]
      .addField(_.age, SchemaExpr.literal(Option.empty[Int]))
      .addField(_.nick, SchemaExpr.literal(Option.empty[String]))
      .build

  private val maybeMigration =
    Migration
      .newBuilder[V1.User, WithMaybe.User]
      .addField(_.nick, SchemaExpr.literal(Maybe.absent: Maybe[String]))
      .build

  private val mixedMigration =
    Migration
      .newBuilder[V1.User, Mixed.User]
      .addField(_.nick, SchemaExpr.literal(Option.empty[String]))
      .addField(_.age, SchemaExpr.literal(7))
      .build

  /**
   * Starts an engine that has no event stores on rows written with `V1.User`,
   * and returns what is left of them.
   */
  private def migrateWithoutEventStores(
    lazyRebuild: Boolean
  ): Task[(Option[V1.User], Option[V1.User], Option[String])] =
    ZIO.scoped {
      for {
        cache  <- TransactorCache.make()
        path   <- tempDb
        old    <- seedV1(path, cache)
        store  <- SQLiteProjectionStore.make[WithInt.User](path, cache)
        engine <- ProjectionEngine.makeWithStores(
                    List(intSpec),
                    Map(intSpec.name -> store),
                    Map.empty,
                    cache,
                    ProjectionEngineConfig.default.copy(lazyRebuild = lazyRebuild)
                  )
        _      <- engine.registerMigration(intSpec, intMigration)
        _      <- engine.start
        _      <- engine.query(intSpec, "u1").either
        alice  <- old.findById("u1")
        orphan <- old.findById("orphan")
        hash   <- old.getSchemaHash
      } yield (alice, orphan, hash)
    }

  // Adds the first column, then runs `onSecond` instead of adding the second one
  private def stopAtSecondColumn[A](
    onSecond: Task[Unit]
  ): SQLiteProjectionStore[A] => ProjectionStore[A] = { store =>
    var calls = 0
    new AddColumnStore[A](
      store,
      (name, sqlType) =>
        ZIO.suspend {
          calls += 1
          if (calls == 1) store.addColumn(name, sqlType) else onSecond
        }
    )
  }

  /**
   * Starts an engine that dies between the two columns of `optionMigration`,
   * then starts a second one on the same file.
   */
  private val migrateAfterCrash
    : Task[(Boolean, Option[String], Option[WithOption.User], Option[WithOption.User], Option[String])] =
    ZIO.scoped {
      for {
        cache  <- TransactorCache.make()
        path   <- tempDb
        _      <- seedV1(path, cache)
        store  <- SQLiteProjectionStore.make[WithOption.User](path, cache)
        source <- events
        engine  = (s: ProjectionStore[WithOption.User]) =>
                   ProjectionEngine
                     .makeWithStores(
                       List(optionSpec),
                       Map(optionSpec.name -> s),
                       Map("users"         -> (source: EventStore[?])),
                       cache
                     )
                     .tap(_.registerMigration(optionSpec, optionMigration))
        first   <- engine(stopAtSecondColumn[WithOption.User](ZIO.die(new RuntimeException("crash")))(store))
        crashed <- ZIO.scoped(first.start).exit
        between <- store.getSchemaHash
        second  <- engine(store)
        _       <- second.start
        alice   <- second.query(optionSpec, "u1")
        orphan  <- second.query(optionSpec, "orphan")
        hash    <- store.getSchemaHash
      } yield (crashed.isFailure, between, alice, orphan, hash)
    }

  private val tallySpec: Projection[TallyV2.User] =
    Projection[TallyV2.User]("users")
      .from("users")
      .routeToSelf
      .on[Registered]
      .aggregate(FieldUpdate.Increment("count", 1L))

  private val tallyMigration =
    Migration
      .newBuilder[TallyV1.User, TallyV2.User]
      .addField(_.note, SchemaExpr.literal(Option.empty[String]))
      .build

  /**
   * A count of 3 from 3 events. In the first engine `addColumn` fails, and the
   * full rebuild that follows stops at its `failingWrite`th watermark write: 1
   * is the reset before the replay, 2 the save after it. Then a second engine
   * starts on the same file.
   */
  private def restartAfterStoppedRebuild(failingWrite: Int, stop: Task[Unit]): Task[Option[Long]] =
    ZIO.scoped {
      for {
        cache  <- TransactorCache.make()
        path   <- tempDb
        old    <- SQLiteProjectionStore.make[TallyV1.User](path, cache)
        _      <- old.upsert(TallyV1.User("u1", 3L))
        _      <- old.updateSchemaHash(SchemaHash.compute[TallyV1.User])
        _      <- old.updateLastProcessedSeqFor("users", 3L)
        source <- InMemEventStore.make[Any]
        _      <- ZIO.foreachDiscard(1 to 3)(_ => source.append("u1", Registered("Alice", 30, "Al")))
        store  <- SQLiteProjectionStore.make[TallyV2.User](path, cache)
        writes <- Ref.make(0)
        broken  = new AddColumnStore[TallyV2.User](
                   store,
                   (_, _) => ZIO.fail(new RuntimeException("database is locked")),
                   writes.updateAndGet(_ + 1).flatMap(n => stop.when(n == failingWrite).unit)
                 )
        engine = (s: ProjectionStore[TallyV2.User]) =>
                   ProjectionEngine
                     .makeWithStores(
                       List(tallySpec),
                       Map(tallySpec.name -> s),
                       Map("users"        -> (source: EventStore[?])),
                       cache
                     )
                     .tap(_.registerMigration(tallySpec, tallyMigration))
        first  <- engine(broken)
        _      <- ZIO.scoped(first.start).exit
        second <- engine(store)
        _      <- second.start
        row    <- second.query(tallySpec, "u1")
      } yield row.map(_.count)
    }

  def spec: Spec[Any, Any] = suite("SQLiteMigrationShortcutSpec")(
    test("a fallback rebuild that fails after the replay is done again, not counted twice") {
      restartAfterStoppedRebuild(2, ZIO.fail(new RuntimeException("database is locked")))
        .map(count => assertTrue(count.contains(3L)))
    },
    test("a crash right after the fallback rebuild dropped the table loses no rows") {
      restartAfterStoppedRebuild(1, ZIO.die(new RuntimeException("crash")))
        .map(count => assertTrue(count.contains(3L)))
    },
    test("a column that cannot be added means a full rebuild") {
      val fail = ZIO.fail(new RuntimeException("database is locked"))
      migrate(optionSpec, optionMigration, wrap = stopAtSecondColumn[WithOption.User](fail)).map {
        case (alice, orphan, hash) =>
          assertTrue(
            alice.contains(WithOption.User("u1", "Alice", Some(30), Some("Al"))),
            orphan.isEmpty,
            hash.contains(SchemaHash.compute[WithOption.User])
          )
      }
    },
    test("the next start finishes a shortcut that crashed between two columns") {
      migrateAfterCrash.map { case (crashed, between, alice, orphan, hash) =>
        assertTrue(
          crashed,
          between.contains(SchemaHash.compute[V1.User]),
          alice.contains(WithOption.User("u1", "Alice", None, None)),
          orphan.contains(WithOption.User("orphan", "Orphan", None, None)),
          hash.contains(SchemaHash.compute[WithOption.User])
        )
      }
    },
    test("an added Int field is filled by a full rebuild") {
      migrate(intSpec, intMigration).map { case (alice, orphan, hash) =>
        assertTrue(
          alice.contains(WithInt.User("u1", "Alice", 30)),
          orphan.isEmpty,
          hash.contains(SchemaHash.compute[WithInt.User])
        )
      }
    },
    test("an added String field is filled by a full rebuild") {
      migrate(stringSpec, stringMigration).map { case (alice, orphan, hash) =>
        assertTrue(
          alice.contains(WithString.User("u1", "Alice", "Al")),
          orphan.isEmpty,
          hash.contains(SchemaHash.compute[WithString.User])
        )
      }
    },
    test("added Option fields take the shortcut and keep the old rows") {
      migrate(optionSpec, optionMigration).map { case (alice, orphan, hash) =>
        assertTrue(
          alice.contains(WithOption.User("u1", "Alice", None, None)),
          orphan.contains(WithOption.User("orphan", "Orphan", None, None)),
          hash.contains(SchemaHash.compute[WithOption.User])
        )
      }
    },
    test("added renamed fields take the shortcut under their column names") {
      migrate(renamedSpec, renamedMigration).map { case (alice, orphan, hash) =>
        assertTrue(
          alice.contains(WithRenamed.User("u1", "Alice", None, None)),
          orphan.contains(WithRenamed.User("orphan", "Orphan", None, None)),
          hash.contains(SchemaHash.compute[WithRenamed.User])
        )
      }
    },
    test("an added optional record means a full rebuild") {
      migrate(recordSpec, recordMigration).map { case (alice, orphan, hash) =>
        assertTrue(
          alice.contains(WithRecord.User("u1", "Alice", Some(WithRecord.Contact("Al")))),
          orphan.isEmpty,
          hash.contains(SchemaHash.compute[WithRecord.User])
        )
      }
    },
    test("an added Maybe field takes the shortcut and keeps the old rows") {
      migrate(maybeSpec, maybeMigration).map { case (alice, orphan, hash) =>
        assertTrue(
          alice.contains(WithMaybe.User("u1", "Alice", Maybe.absent)),
          orphan.contains(WithMaybe.User("orphan", "Orphan", Maybe.absent)),
          hash.contains(SchemaHash.compute[WithMaybe.User])
        )
      }
    },
    test("an Option field added together with an Int field means a full rebuild") {
      migrate(mixedSpec, mixedMigration).map { case (alice, orphan, hash) =>
        assertTrue(
          alice.contains(Mixed.User("u1", "Alice", Some("Al"), 30)),
          orphan.isEmpty,
          hash.contains(SchemaHash.compute[Mixed.User])
        )
      }
    },
    test("with lazyRebuild an added Int field is filled by a full rebuild") {
      migrate(intSpec, intMigration, lazyRebuild = true).map { case (alice, orphan, _) =>
        assertTrue(alice.contains(WithInt.User("u1", "Alice", 30)), orphan.isEmpty)
      }
    },
    test("an engine without event stores leaves the rows and the schema hash as they are") {
      migrateWithoutEventStores(lazyRebuild = false).map { case (alice, orphan, hash) =>
        assertTrue(
          alice.contains(oldAlice),
          orphan.contains(oldOrphan),
          hash.contains(SchemaHash.compute[V1.User])
        )
      }
    },
    test("with lazyRebuild an engine without event stores leaves the rows and the schema hash as they are") {
      migrateWithoutEventStores(lazyRebuild = true).map { case (alice, orphan, hash) =>
        assertTrue(
          alice.contains(oldAlice),
          orphan.contains(oldOrphan),
          hash.contains(SchemaHash.compute[V1.User])
        )
      }
    }
  ) @@ TestAspect.withLiveClock
}
