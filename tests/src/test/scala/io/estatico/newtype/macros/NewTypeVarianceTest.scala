package io.estatico.newtype.macros

import io.estatico.newtype.ops._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/*
 * Regression: newtypes with variance annotations on their type parameters.
 *
 * The plugin built one type-parameter clause WITH variance (`[+C <: Animal]`) and used it both
 * for the generated types (valid) and for the generated methods (`def apply[+C]`, `def unapply[+C]`,
 * the Coercible `implicit def`s, `implicit class Ops$newtype[+C]`), which Scala 3 rejects with
 * "no +/- variance annotation allowed here". Once that is fixed, bounds were also dropped in the
 * Ops class of a newtype with instance methods, in `deriving` and in `unsafeWrapM`/`unsafeUnwrapM`
 * ("Type argument C does not conform to upper bound Animal"), and `derivingK[TC[_[_]]]` was
 * generated for bounded / multi-parameter newtypes, where it cannot type-check (see NewTypeTypeParamsTest).
 *
 * The cases below compile and behave the same with io.estatico newtype on Scala 2.13.
 */
class NewTypeVarianceTest extends AnyFlatSpec with Matchers {

  import NewTypeVarianceTest._

  behavior of "@newtype with a covariant, bounded type parameter and an instance method"

  it should "be covariant in its type parameter" in {
    val narrow: Herd[Cat] = Herd(List(Cat("tom", "grey")))
    val wide: Herd[Animal] = narrow
    wide.size shouldBe 1
    wide.value shouldBe List(Cat("tom", "grey"))
  }

  it should "let a covariant case class store it and widen" in {
    val barn = Barn(Herd(List(Cat("a", "b"))), locked = true)
    val wide: Barn[Animal] = barn.widen
    wide.herd.size shouldBe 1
    wide.locked shouldBe true
  }

  it should "derive a bounded type class instance with `deriving`" in {
    Herd.show[Cat].show(Herd(List(Cat("a", "b"), Cat("c", "d")))) shouldBe "a=b,c=d"
  }

  it should "take the type class first in `deriving`, as io.estatico newtype does" in {
    Herd.deriving[ShowIt, Cat].show(Herd(List(Cat("a", "b")))) shouldBe "a=b"
  }

  it should "coerce, also inside a type constructor" in {
    val e = Herd(List(Cat("a", "b")))
    e.coerce[List[Cat]] shouldBe List(Cat("a", "b"))
    Option(List(Cat("a", "b"))).coerce[Option[Herd[Cat]]].map(_.size) shouldBe Some(1)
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
    val r: Rel[Cat, String] = Rel((Cat("a", "b"), "x"))
    val wide: Rel[Animal, String] = r
    wide.left shouldBe Cat("a", "b")
    wide.value._2 shouldBe "x"
    r.coerce[(Cat, String)] shouldBe ((Cat("a", "b"), "x"))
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

  sealed trait Animal
  final case class Cat(name: String, color: String) extends Animal
  object Cat {
    implicit val show: ShowIt[Cat] = (c: Cat) => s"${c.name}=${c.color}"
  }

  // bounded + covariant, with an instance method
  @newtype final case class Herd[+C <: Animal](value: List[C]) {
    def size: Int = value.size
  }
  object Herd {
    def show[C <: Animal: ShowIt]: ShowIt[Herd[C]] = deriving
  }

  // a covariant case class that only compiles while Herd is covariant
  final case class Barn[+C <: Animal](herd: Herd[C], locked: Boolean) {
    def widen: Barn[Animal] = this
  }

  @newtype(unapply = true) final case class Boxed[+A](value: A)

  // contravariant
  @newtype final case class Predicate[-A](f: A => Boolean) {
    def test(a: A): Boolean = f(a)
  }

  // two type parameters: bounded covariant + invariant, with an instance method
  @newtype final case class Rel[+A <: Animal, B](value: (A, B)) {
    def left: A = value._1
  }

  // two unbounded type parameters, contravariant + covariant
  @newtype final case class Fn[-A, +B](value: A => B) {
    def run(a: A): B = value(a)
  }
}
