package io.estatico.newtype.macros

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/*
 * Regression: an instance method of a @newtype keeps its whole signature.
 *
 * The plugin printed each method again from parts of its tree and wrapped every parameter clause in parentheses,
 * the type-parameter clause included, so
 *
 *     def as[S <: Shape: Build]: S
 *
 * was generated as `def as(S = : Build): S` ("':' expected, but '=' found"). Of a value parameter only the name and
 * the type were copied (no `implicit`, no default argument), and the method's own modifiers were dropped, so a
 * `private` helper became a public extension method.
 *
 * The cases below compile and behave the same with io.estatico newtype on Scala 2.13.
 */
class NewTypeMethodSignatureTest extends AnyFlatSpec with Matchers {

  import NewTypeMethodSignatureTest._

  behavior of "@newtype instance method with type parameters"

  it should "keep an upper bound and a context bound" in {
    Sides(4).as[Square] shouldBe Square(4)
    Sides(3).as[Triangle] shouldBe Triangle(3)
    "Sides(4).as[String]" shouldNot typeCheck
  }

  it should "keep a lower bound" in {
    val shapes: List[Shape] = Sides(3).prependTo[Shape](List(Square(1)))
    shapes shouldBe List(Triangle(3), Square(1))
  }

  it should "keep a higher-kinded type parameter" in {
    Sides(4).in[Option](new Wrap[Option] { def wrap[A](a: A): Option[A] = Some(a) }) shouldBe Some(4)
  }

  it should "keep a type parameter followed by value parameter clauses" in {
    Sides(4).plus(2L) shouldBe 6
    Sides(4).pairWith("x")(_.length) shouldBe ((4, 1))
  }

  behavior of "@newtype instance method with value parameters"

  it should "keep an implicit parameter clause" in {
    implicit val unit: Sides.LengthUnit = Sides.LengthUnit("cm")
    Sides(4).perimeter(5) shouldBe "20cm"
  }

  it should "keep default arguments" in {
    Sides(4).scaled() shouldBe 8
    Sides(4).scaled(by = 3) shouldBe 12
  }

  it should "keep repeated and by-name parameters" in {
    Sides(4).plusAll(1, 2, 3) shouldBe 10
    Sides(4).plusAll() shouldBe 4
    var evaluated = 0
    Sides(0).orElse { evaluated += 1; 9 } shouldBe 9
    Sides(4).orElse { evaluated += 1; 9 } shouldBe 4
    evaluated shouldBe 1
  }

  behavior of "@newtype instance method with modifiers"

  it should "keep `private`" in {
    Sides(4).quadrupled shouldBe 16
    "Sides(4).doubled" shouldNot typeCheck
  }

  it should "keep a symbolic name and `final`" in {
    (Sides(4) |+| Sides(3)).value shouldBe 7
    Sides(4).unchanged.value shouldBe 4
  }

  behavior of "@newtype with type parameters and instance methods"

  it should "combine the newtype's type parameters with the method's" in {
    Cage(List(Square(1), Square(2))).mapAll(_.side) shouldBe List(1, 2)
    Cage(List(Square(2))).firstAs[Shape] shouldBe Some(Square(2))
  }
}

object NewTypeMethodSignatureTest {

  sealed trait Shape
  final case class Square(side: Int) extends Shape
  final case class Triangle(side: Int) extends Shape

  trait Build[S] {
    def build(n: Int): S
  }
  object Build {
    implicit val square: Build[Square] = new Build[Square] { def build(n: Int): Square = Square(n) }
    implicit val triangle: Build[Triangle] = new Build[Triangle] { def build(n: Int): Triangle = Triangle(n) }
    implicit val string: Build[String] = new Build[String] { def build(n: Int): String = n.toString }
  }

  trait Wrap[F[_]] {
    def wrap[A](a: A): F[A]
  }

  @newtype final case class Sides(value: Int) {

    // upper bound + context bound, no value parameters
    def as[S <: Shape: Build]: S = implicitly[Build[S]].build(value)

    // lower bound
    def prependTo[S >: Triangle](shapes: List[S]): List[S] = Triangle(value) :: shapes

    // higher-kinded
    def in[F[_]](w: Wrap[F]): F[Int] = w.wrap(value)

    // type parameter + implicit clause
    def plus[N](n: N)(implicit num: Numeric[N]): Int = value + num.toInt(n)

    // two type parameters + two value clauses
    def pairWith[A, B](a: A)(f: A => B): (Int, B) = (value, f(a))

    // implicit clause only
    def perimeter(length: Int)(implicit unit: Sides.LengthUnit): String = s"${value * length}${unit.name}"

    def scaled(by: Int = 2): Int = value * by

    def plusAll(ns: Int*): Int = value + ns.sum

    def orElse(other: => Int): Int = if (value == 0) other else value

    private def doubled: Int = value * 2

    def quadrupled: Int = doubled * 2

    def |+|(other: Sides): Sides = Sides(value + other.value)

    final def unchanged: Sides = Sides(value)
  }
  object Sides {
    final case class LengthUnit(name: String)
  }

  @newtype final case class Cage[A](value: List[A]) {
    def mapAll[B](f: A => B): List[B] = value.map(f)
    def firstAs[B >: A]: Option[B] = value.headOption
  }
}
