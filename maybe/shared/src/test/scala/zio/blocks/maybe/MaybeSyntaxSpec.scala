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

package zio.blocks.maybe

import zio.test._

/**
 * Exercises every operation in `MaybeSyntax` on both a present and an absent
 * value, including the `withFilter` view a for-comprehension uses.
 */
object MaybeSyntaxSpec extends ZIOSpecDefault {

  private val presentInt: Maybe[Int]       = Maybe.present(3)
  private val absentInt: Maybe[Int]        = Maybe.absent
  private val presentString: Maybe[String] = Maybe.present("value")
  private val absentString: Maybe[String]  = Maybe.absent

  def spec = suite("Maybe syntax")(
    test("presence predicates agree for a present value") {
      assertTrue(
        presentInt.isPresent,
        presentInt.isDefined,
        presentInt.nonEmpty,
        !presentInt.isAbsent,
        !presentInt.isEmpty
      )
    },
    test("presence predicates agree for an absent value") {
      assertTrue(
        absentInt.isAbsent,
        absentInt.isEmpty,
        !absentInt.isPresent,
        !absentInt.isDefined,
        !absentInt.nonEmpty
      )
    },
    test("get, getOrElse and orElse select the present value") {
      var defaultEvaluated        = false
      var alternativeEval         = false
      def default: Int            = { defaultEvaluated = true; 9 }
      def alternative: Maybe[Int] = { alternativeEval = true; Maybe.present(9) }
      assertTrue(
        presentInt.get == 3,
        presentInt.getOrElse(default) == 3,
        !defaultEvaluated,
        presentInt.orElse(alternative).contains(3),
        !alternativeEval
      )
    },
    test("get, getOrElse and orElse fall back on an absent value") {
      var defaultEvaluated        = false
      var alternativeEval         = false
      def default: Int            = { defaultEvaluated = true; 9 }
      def alternative: Maybe[Int] = { alternativeEval = true; Maybe.present(9) }
      val thrown                  = scala.util.Try(absentInt.get).failed.toOption
      assertTrue(
        absentInt.getOrElse(default) == 9,
        defaultEvaluated,
        absentInt.orElse(alternative).contains(9),
        alternativeEval,
        thrown.exists(_.isInstanceOf[NoSuchElementException])
      )
    },
    test("orNull returns the value or null") {
      assertTrue(
        presentString.orNull == "value",
        absentString.orNull == null,
        Maybe.present(null: String).orNull == null
      )
    },
    test("fold runs the matching branch and ignores the other") {
      assertTrue(
        presentInt.fold("absent")(value => s"present($value)") == "present(3)",
        absentInt.fold("absent")(value => s"present($value)") == "absent"
      )
    },
    test("toOption, toList, toSeq and iterator expose a present value") {
      assertTrue(
        presentInt.toOption == Some(3),
        presentInt.toList == List(3),
        presentInt.toSeq == Seq(3),
        presentInt.iterator.toList == List(3)
      )
    },
    test("toOption, toList, toSeq and iterator are empty for an absent value") {
      assertTrue(
        absentInt.toOption == None,
        absentInt.toList.isEmpty,
        absentInt.toSeq.isEmpty,
        absentInt.iterator.isEmpty
      )
    },
    test("toOption keeps a present null as Some(null)") {
      assertTrue(Maybe.present(null: String).toOption == Some(null))
    },
    test("toRight and toLeft build the expected Either") {
      assertTrue(
        presentInt.toRight("missing") == Right(3),
        absentInt.toRight("missing") == Left("missing"),
        presentString.toLeft("missing") == Left("value"),
        absentString.toLeft("missing") == Right("missing")
      )
    },
    test("map and flatMap transform a present value") {
      assertTrue(
        presentInt.map(_ + 1).contains(4),
        presentInt.map(_ => null: String).isPresent,
        presentInt.map(_ => null: String).get == null,
        presentInt.flatMap(value => Maybe.present(value * 2)).contains(6),
        presentInt.flatMap(_ => Maybe.absent[Int]).isAbsent
      )
    },
    test("map and flatMap leave an absent value absent") {
      assertTrue(
        absentInt.map(_ + 1).isAbsent,
        absentInt.flatMap(value => Maybe.present(value * 2)).isAbsent
      )
    },
    test("flatten removes one level of nesting") {
      val nestedPresent: Maybe[Maybe[Int]] = Maybe.present(Maybe.present(3))
      val nestedAbsent: Maybe[Maybe[Int]]  = Maybe.present(Maybe.absent[Int])
      val absentNested: Maybe[Maybe[Int]]  = Maybe.absent
      assertTrue(
        nestedPresent.flatten.contains(3),
        nestedAbsent.flatten.isAbsent,
        absentNested.flatten.isAbsent
      )
    },
    test("foreach runs only for a present value") {
      var presentCalls = 0
      var absentCalls  = 0
      presentInt.foreach(_ => presentCalls += 1)
      absentInt.foreach(_ => absentCalls += 1)
      assertTrue(presentCalls == 1, absentCalls == 0)
    },
    test("contains, exists and forall inspect a present value") {
      assertTrue(
        presentInt.contains(3),
        !presentInt.contains(4),
        presentInt.exists(_ == 3),
        !presentInt.exists(_ == 4),
        presentInt.forall(_ > 0),
        !presentInt.forall(_ > 10)
      )
    },
    test("contains, exists and forall use the empty-case defaults for an absent value") {
      assertTrue(
        !absentInt.contains(3),
        !absentInt.exists(_ => true),
        absentInt.forall(_ => false)
      )
    },
    test("filter and filterNot keep or drop a present value") {
      assertTrue(
        presentInt.filter(_ > 0).contains(3),
        presentInt.filter(_ > 10).isAbsent,
        presentInt.filterNot(_ > 10).contains(3),
        presentInt.filterNot(_ > 0).isAbsent,
        absentInt.filter(_ => true).isAbsent,
        absentInt.filterNot(_ => false).isAbsent
      )
    },
    test("collect applies a defined partial function and drops other values") {
      assertTrue(
        presentInt.collect { case 3 => "three" }.contains("three"),
        presentInt.collect { case 4 => "four" }.isAbsent,
        absentInt.collect { case 3 => "three" }.isAbsent
      )
    },
    test("withFilter view supports map, flatMap, foreach and chained guards") {
      val view = presentInt.withFilter(_ > 0)
      var seen = 0
      view.foreach(seen += _)
      assertTrue(
        view.map(_ + 1).contains(4),
        view.flatMap(value => Maybe.present(value * 2)).contains(6),
        seen == 3,
        view.withFilter(_ % 2 == 1).map(_ + 10).contains(13),
        presentInt.withFilter(_ > 10).map(_ + 1).isAbsent,
        absentInt.withFilter(_ => true).map(_ + 1).isAbsent
      )
    },
    test("a for-comprehension guard keeps only values that satisfy it") {
      val kept = for {
        value <- presentInt
        if value % 2 == 1
      } yield value + 1
      val dropped = for {
        value <- presentInt
        if value % 2 == 0
      } yield value + 1
      val absent = for {
        value <- absentInt
        if value > 0
      } yield value + 1
      assertTrue(kept.contains(4), dropped.isAbsent, absent.isAbsent)
    },
    test("zip combines present values and is absent when either side is absent") {
      assertTrue(
        presentInt.zip(presentString).contains((3, "value")),
        presentInt.zip(absentString).isAbsent,
        absentInt.zip(presentString).isAbsent,
        absentInt.zip(absentString).isAbsent
      )
    },
    test("unzip splits a present pair and an absent pair") {
      val pair: Maybe[(Int, String)]       = Maybe.present((1, "one"))
      val absentPair: Maybe[(Int, String)] = Maybe.absent
      assertTrue(
        pair.unzip == (Maybe.present(1), Maybe.present("one")),
        absentPair.unzip == (Maybe.absent[Int], Maybe.absent[String])
      )
    },
    test("unzip3 splits a present triple and an absent triple") {
      val triple: Maybe[(Int, String, Boolean)]       = Maybe.present((1, "one", true))
      val absentTriple: Maybe[(Int, String, Boolean)] = Maybe.absent
      assertTrue(
        triple.unzip3 == (Maybe.present(1), Maybe.present("one"), Maybe.present(true)),
        absentTriple.unzip3 == (Maybe.absent[Int], Maybe.absent[String], Maybe.absent[Boolean])
      )
    },
    test("present wrappers hash equal for null and non-null values") {
      val nullPresent = Maybe.present(null: String)
      val nested      = Maybe.present(nullPresent)
      assertTrue(
        nullPresent.hashCode == nullPresent.hashCode,
        nested.hashCode == nested.hashCode
      )
    },
    test("internal helpers recognise absent and wrapped values") {
      assertTrue(
        Maybe.unsafeIsAbsent(absentInt),
        !Maybe.unsafeIsAbsent(presentInt),
        Maybe.unsafeWrap[Int](null).isAbsent,
        Maybe.unsafeWrap[Int](1).contains(1)
      )
    }
  )
}
