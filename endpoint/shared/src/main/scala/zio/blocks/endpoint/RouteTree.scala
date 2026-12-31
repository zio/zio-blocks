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

package zio.blocks.endpoint

import scala.collection.immutable.ListMap

import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe
import zio.http.{Method, Path}

/**
 * A routing table that maps a request's method and path to a value of type `A`,
 * such as a handler. It is a tree keyed by method, then by one path segment per
 * level.
 *
 * At each level a literal segment is tried first; when it leads to no route,
 * the capturing segments are tried in this order: int, long, UUID, bool,
 * string, segments built with `~`, trailing. So `/notes/42` goes to a
 * `{id: Int}` route before a `{slug: String}` one, and a string capture at a
 * level wins over a `~` segment beside it. Only the shape of each segment is
 * checked: a `transformOrFail` decoder does not run, so the route found can
 * still fail to decode the path. The trailing slash of the request path is
 * ignored.
 *
 * A `HEAD` request with no matching `HEAD` route uses the `GET` routes. A
 * trailing route such as `/assets/...` also matches its prefix `/assets` when
 * there is no exact route for it. Adding a route that has the same method and
 * segment shapes as an existing one replaces its value, and so does `merge`
 * (the right-hand tree wins).
 *
 * {{{
 * import zio.blocks.endpoint.RoutePattern._
 * import zio.http.{Method, Path}
 *
 * val routes = RouteTree
 *   .empty[String]
 *   .add(Method.GET / "notes" / "latest", "latest note")
 *   .add(Method.GET / "notes" / PathCodec.int("id"), "note by id")
 *   .add(Method.GET / "notes" / PathCodec.string("slug"), "note by slug")
 *
 * routes.get(Method.GET, Path("/notes/latest")) // Maybe.present(latest note)
 * routes.get(Method.GET, Path("/notes/42"))     // Maybe.present(note by id)
 * routes.get(Method.GET, Path("/notes/hello"))  // Maybe.present(note by slug)
 * routes.get(Method.HEAD, Path("/notes/42"))    // Maybe.present(note by id)
 * routes.get(Method.POST, Path("/notes/42"))    // Maybe.absent
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/endpoint/route-tree/ RouteTree]]
 */
final case class RouteTree[A](
  roots: Map[Method, SegmentSubtree[A]]
) { self =>

  /**
   * Adds `value` under every method and path that `pattern.alternatives` gives
   * (so `Method.ANY` adds it under all ten standard methods). A route with the
   * same method and segment shapes as an existing one replaces it; the capture
   * names do not count, so `/notes/{id}` and `/notes/{n}` (both `Int`) are the
   * same route.
   *
   * A pattern with an empty path stores a route for `/`, and an `orElse` branch
   * that is the empty path adds its alternative too. Throws
   * `IllegalStateException` for an `orElse` branch that is not a single literal
   * or the empty path, such as `PathCodec("api/v1")`.
   */
  def add[A1 >: A](pattern: RoutePattern[?], value: A1): RouteTree[A1] =
    pattern.alternatives.foldLeft(this.asInstanceOf[RouteTree[A1]]) { (tree, alternative) =>
      tree.addSingle(alternative, value)
    }

  private def addSingle[A1 >: A](pattern: RoutePattern[?], value: A1): RouteTree[A1] = {
    val widened  = roots.asInstanceOf[Map[Method, SegmentSubtree[A1]]]
    val segments = RouteTree.flattenPathCodec(pattern.pathCodec)
    val subtree  = SegmentSubtree.single(segments, value)
    val existing = widened.getOrElse(pattern.method, SegmentSubtree.empty[A1])
    RouteTree(widened.updated(pattern.method, existing.merge(subtree)))
  }

  /**
   * Finds the value for a request, or `Maybe.absent`. A `HEAD` request with no
   * matching `HEAD` route falls back to the `GET` routes. `add` never stores
   * `Method.ANY` as a key, so looking it up finds nothing.
   */
  def get(method: Method, path: Path): Maybe[A] =
    Maybe.fromOption(roots.get(method)).flatMap(_.get(path.segments, 0)).orElse {
      if (method == Method.HEAD) Maybe.fromOption(roots.get(Method.GET)).flatMap(_.get(path.segments, 0))
      else Maybe.absent
    }

  /**
   * Combines two trees; where both have a route with the same method and
   * segment shapes, the one from `that` wins.
   */
  def merge[A1 >: A](that: RouteTree[A1]): RouteTree[A1] = {
    val mergedRoots = (self.roots.keySet ++ that.roots.keySet).iterator.map { method =>
      val left  = self.roots.getOrElse(method, SegmentSubtree.empty[A1])
      val right = that.roots.getOrElse(method, SegmentSubtree.empty[A1])
      method -> left.merge(right)
    }.toMap
    RouteTree(mergedRoots)
  }

  /**
   * Applies `f` to every value, keeping the routes.
   */
  def map[B](f: A => B): RouteTree[B] =
    RouteTree(roots.map { case (method, subtree) => method -> subtree.map(f) })
}

/**
 * Builds route trees.
 */
object RouteTree {

  /**
   * A tree with no routes.
   */
  def empty[A]: RouteTree[A] = RouteTree(Map.empty)

  private[endpoint] def flattenPathCodec(codec: PathCodec[?]): Chunk[SegmentCodec[?]] =
    codec match {
      case PathCodec.Segment(seg)           => Chunk(seg)
      case PathCodec.Concat(left, right, _) => flattenPathCodec(left) ++ flattenPathCodec(right)
      case PathCodec.Transform(inner, _, _) => flattenPathCodec(inner)
      case PathCodec.Ignored(inner)         => flattenPathCodec(inner)
      case PathCodec.Fallback(_, _)         =>
        throw new IllegalStateException("Fallback paths must be expanded before flattening")
    }
}

/**
 * One level of a [[RouteTree]]: `literals` holds the branches for literal
 * segments, `others` the branches for capturing segments keyed by
 * [[SegmentCodec.Key]], and `value` the route that ends at this level. In a
 * tree built with `add` or `merge`, `others` is sorted in match order (see
 * [[RouteTree]]).
 */
final case class SegmentSubtree[A](
  literals: Map[String, SegmentSubtree[A]],
  others: ListMap[SegmentCodec.Key, (SegmentCodec[?], SegmentSubtree[A])],
  value: Maybe[A]
) { self =>

  /**
   * Looks up the route for `segments`, starting at `index`. A literal branch is
   * tried first, then the capturing branches in order, each tested with
   * [[SegmentCodec.matches]], which checks the segment's shape without decoding
   * it. When the segments run out, the value at this level is returned, or else
   * the value of a trailing branch below it.
   */
  def get(segments: Chunk[String], index: Int): Maybe[A] =
    if (index >= segments.length) {
      value.orElse(Maybe.fromOption(others.get(SegmentCodec.Key.Trailing)).flatMap(_._2.value))
    } else {
      val segment = segments(index)
      Maybe.fromOption(literals.get(segment)).flatMap(_.get(segments, index + 1)).orElse {
        var result: Maybe[A] = Maybe.absent
        val candidates       = others.iterator
        while (result.isEmpty && candidates.hasNext) {
          val (_, (codec, subtree)) = candidates.next()
          val consumed              = SegmentCodec.matches(codec, segments, index)
          if (consumed > 0) result = subtree.get(segments, index + consumed)
        }
        result
      }
    }

  /**
   * Combines two levels branch by branch; where both have a value, the one from
   * `that` wins. For a capturing branch on both sides, the segment codec of
   * this level is kept.
   */
  def merge[A1 >: A](that: SegmentSubtree[A1]): SegmentSubtree[A1] = {
    val mergedLiterals = (self.literals.keySet ++ that.literals.keySet).iterator.map { key =>
      val left  = self.literals.getOrElse(key, SegmentSubtree.empty[A1])
      val right = that.literals.getOrElse(key, SegmentSubtree.empty[A1])
      key -> left.merge(right)
    }.toMap

    val mergedOthers = {
      val keys = (self.others.keySet ++ that.others.keySet).toList.distinct.sorted
      ListMap.from(keys.map { key =>
        val leftEntry = Maybe.fromOption(self.others.get(key)).map { case (codec, subtree) =>
          codec -> subtree.asInstanceOf[SegmentSubtree[A1]]
        }
        val rightEntry = Maybe.fromOption(that.others.get(key))
        val merged     = leftEntry.fold(rightEntry) { case (leftCodec, leftSubtree) =>
          rightEntry.fold(Maybe.present(leftCodec -> leftSubtree)) { case (_, rightSubtree) =>
            Maybe.present(leftCodec -> leftSubtree.merge(rightSubtree))
          }
        }
        key -> merged.getOrElse(throw new IllegalStateException(s"Missing route subtree for key: $key"))
      })
    }

    SegmentSubtree(mergedLiterals, mergedOthers, that.value.orElse(self.value))
  }

  /**
   * Applies `f` to every value below this level.
   */
  def map[B](f: A => B): SegmentSubtree[B] =
    SegmentSubtree(
      literals = literals.map { case (key, subtree) => key -> subtree.map(f) },
      others = ListMap.from(others.map { case (key, entries) =>
        key -> (entries._1 -> entries._2.map(f))
      }),
      value = value.map(f)
    )
}

/**
 * Builds route tree levels.
 */
object SegmentSubtree {

  /**
   * A level with no branches and no value.
   */
  def empty[A]: SegmentSubtree[A] = SegmentSubtree(Map.empty, ListMap.empty, Maybe.absent)

  /**
   * Builds the chain of levels for one route: one level per segment, with
   * `value` at the end. [[SegmentCodec.Empty]] segments are skipped.
   */
  def single[A](segments: Chunk[SegmentCodec[?]], value: A): SegmentSubtree[A] = {
    val filtered = segments.filter(_ != SegmentCodec.Empty)
    filtered.foldRight(SegmentSubtree[A](Map.empty, ListMap.empty, Maybe.present(value))) { case (codec, child) =>
      codec match {
        case SegmentCodec.Literal(value, _, _) =>
          SegmentSubtree(Map(value -> child), ListMap.empty, Maybe.absent)
        case other =>
          SegmentSubtree(Map.empty, ListMap(SegmentCodec.key(other) -> (other -> child)), Maybe.absent)
      }
    }
  }
}
