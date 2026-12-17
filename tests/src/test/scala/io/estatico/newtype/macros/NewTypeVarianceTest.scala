package io.estatico.newtype.macros

import io.estatico.newtype.ops._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/*
 * Regression: newtypes with variance annotations on their type parameters.
 *
 * The plugin built one type-parameter clause WITH variance (`[+C <: Condition]`) and used it both
 * for the generated types (valid) and for the generated methods (`def apply[+C]`, `def unapply[+C]`,
 * the Coercible `implicit def`s, `implicit class Ops$newtype[+C]`), which Scala 3 rejects with
 * "no +/- variance annotation allowed here". Once that is fixed, bounds were also dropped in the
 * Ops class of a newtype with instance methods, in `deriving` and in `unsafeWrapM`/`unsafeUnwrapM`
 * ("Type argument C does not conform to upper bound Condition"), and `derivingK[TC[_[_]]]` was
 * generated for bounded / multi-parameter newtypes, where it cannot type-check.
 *
 * The cases below compile and behave the same with io.estatico newtype on Scala 2.13.
 */
class NewTypeVarianceTest extends AnyFlatSpec with Matchers {

  import NewTypeVarianceTest._

  behavior of "@newtype with a covariant, bounded type parameter and an instance method"

  it should "be covariant in its type parameter" in {
    val narrow: Expression[FieldEquals] = Expression(List(FieldEquals("country", "PL")))
    val wide: Expression[Condition] = narrow
    wide.size shouldBe 1
    wide.value shouldBe List(FieldEquals("country", "PL"))
  }

  it should "let a covariant case class store it and widen" in {
    val exp = LogExp(Expression(List(FieldEquals("a", "b"))), negated = true)
    val wide: LogExp[Condition] = exp.widen
    wide.expr.size shouldBe 1
    wide.negated shouldBe true
  }

  it should "derive a bounded type class instance with `deriving`" in {
    Expression.show[FieldEquals].show(Expression(List(FieldEquals("a", "b"), FieldEquals("c", "d")))) shouldBe "a=b,c=d"
  }

  it should "take the type class first in `deriving`, as io.estatico newtype does" in {
    Expression.deriving[ShowIt, FieldEquals].show(Expression(List(FieldEquals("a", "b")))) shouldBe "a=b"
  }

  it should "coerce, also inside a type constructor" in {
    val e = Expression(List(FieldEquals("a", "b")))
    e.coerce[List[FieldEquals]] shouldBe List(FieldEquals("a", "b"))
    Option(List(FieldEquals("a", "b"))).coerce[Option[Expression[FieldEquals]]].map(_.size) shouldBe Some(1)
  }

  behavior of "@newtype(unapply = true) with a covariant type parameter"

  it should "pattern match and widen" in {
    val b: Boxed[Any] = Boxed[String]("x")
    b match {
      case Boxed(v) => v shouldBe "x"
    }
  }

  behavior of "@newtype with a contravariant type parameter"

  it should "be contravariant in its type parameter" in {
    val any: Predicate[Any] = Predicate[Any](_ != null)
    val str: Predicate[String] = any
    str.test("x") shouldBe true
    str.f("x") shouldBe true
  }

  behavior of "@newtype with two type parameters"

  it should "keep the variance and the bound of each parameter" in {
    val r: Rel[FieldEquals, String] = Rel((FieldEquals("a", "b"), "x"))
    val wide: Rel[Condition, String] = r
    wide.left shouldBe FieldEquals("a", "b")
    wide.value._2 shouldBe "x"
    r.coerce[(FieldEquals, String)] shouldBe ((FieldEquals("a", "b"), "x"))
  }

  it should "work with two unbounded parameters of mixed variance" in {
    val f: Fn[Any, String] = Fn[Any, String](_.toString)
    val g: Fn[Int, Any] = f
    g.run(1) shouldBe "1"
  }
}

object NewTypeVarianceTest {

  trait ShowIt[A] {
    def show(a: A): String
  }
  object ShowIt {
    implicit def list[A](implicit s: ShowIt[A]): ShowIt[List[A]] = (as: List[A]) => as.map(s.show).mkString(",")
  }

  sealed trait Condition
  final case class FieldEquals(field: String, value: String) extends Condition
  object FieldEquals {
    implicit val show: ShowIt[FieldEquals] = (f: FieldEquals) => s"${f.field}=${f.value}"
  }

  // bounded + covariant, with an instance method
  @newtype final case class Expression[+C <: Condition](value: List[C]) {
    def size: Int = value.size
  }
  object Expression {
    def show[C <: Condition: ShowIt]: ShowIt[Expression[C]] = deriving
  }

  // a covariant case class that only compiles while Expression is covariant
  final case class LogExp[+C <: Condition](expr: Expression[C], negated: Boolean) {
    def widen: LogExp[Condition] = this
  }

  @newtype(unapply = true) final case class Boxed[+A](value: A)

  // contravariant
  @newtype final case class Predicate[-A](f: A => Boolean) {
    def test(a: A): Boolean = f(a)
  }

  // two type parameters: bounded covariant + invariant, with an instance method
  @newtype final case class Rel[+A <: Condition, B](value: (A, B)) {
    def left: A = value._1
  }

  // two unbounded type parameters, contravariant + covariant
  @newtype final case class Fn[-A, +B](value: A => B) {
    def run(a: A): B = value(a)
  }
}
