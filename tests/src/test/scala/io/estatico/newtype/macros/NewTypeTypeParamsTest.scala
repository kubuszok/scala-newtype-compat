package io.estatico.newtype.macros

import io.estatico.newtype.ops._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/*
 * Regression: the type parameters of a @newtype are copied to the generated definitions in full.
 *
 * The plugin printed a type parameter as name + bounds. A higher-kinded parameter lost its own parameter clause
 * (`F[_]` became `F`, so `type Repr[F, A] = F[A]` failed with "F does not take type parameters"), and `derivingK`
 * always took `TC[_[_]]`, which fits only a newtype with one unbounded parameter.
 *
 * The cases below compile and behave the same with io.estatico newtype on Scala 2.13.
 */
class NewTypeTypeParamsTest extends AnyFlatSpec with Matchers {

  import NewTypeTypeParamsTest._

  behavior of "@newtype with a higher-kinded type parameter"

  it should "wrap, unwrap and coerce" in {
    val nest: Nest[Option, Int] = Nest(Option(1))
    nest.value shouldBe Some(1)
    nest.coerce[Option[Int]] shouldBe Some(1)
    List(Option(1)).coerce[List[Nest[Option, Int]]].map(_.value) shouldBe List(Some(1))
  }

  it should "run an instance method that uses the type constructor" in {
    Nest[List, Int](List(1, 2)).sizeWith(new Size[List] { def size[A](fa: List[A]): Int = fa.size }) shouldBe 2
  }

  it should "derive a type class instance" in {
    implicit val showOptionInt: ShowIt[Option[Int]] = (o: Option[Int]) => o.fold("-")(_.toString)
    Nest.deriving[ShowIt, Option, Int].show(Nest(Option(3))) shouldBe "3"
  }

  it should "keep the variance of the higher-kinded parameter's own parameter" in {
    val cats: Litter[List, Cat] = Litter(List(Cat("tom")))
    val animals: Litter[List, Animal] = cats
    animals.value shouldBe List(Cat("tom"))
  }

  behavior of "@newtype with a contravariant, bounded type parameter"

  it should "be contravariant and keep the bound" in {
    val anyAnimal: Feeder[Animal] = Feeder[Animal](_.name.length)
    val catsOnly: Feeder[Cat] = anyAnimal
    catsOnly.feed(Cat("tom")) shouldBe 3
    "Feeder[String](_.length)" shouldNot typeCheck
  }

  behavior of "@newtype with a lower-bounded type parameter"

  it should "keep the bound" in {
    Shelter[Animal](List(Cat("tom"))).value shouldBe List(Cat("tom"))
    "Shelter[String](Nil)" shouldNot typeCheck
  }

  behavior of "derivingK"

  it should "work for one unbounded type parameter" in {
    Crate.derivingK[Count].count(Crate(List(1, 2, 3))) shouldBe 3
  }

  it should "work for a bounded type parameter" in {
    Pen.derivingK[CountAnimals].count(Pen(List(Cat("tom"), Cat("felix")))) shouldBe 2
  }

  it should "work for two type parameters" in {
    Tagged.derivingK[Describe2].describe shouldBe "pair"
  }
}

object NewTypeTypeParamsTest {

  trait ShowIt[A] {
    def show(a: A): String
  }

  trait Size[F[_]] {
    def size[A](fa: F[A]): Int
  }

  sealed trait Animal {
    def name: String
  }
  final case class Cat(name: String) extends Animal

  // higher-kinded + plain parameter, with an instance method
  @newtype final case class Nest[F[_], A](value: F[A]) {
    def sizeWith(s: Size[F]): Int = s.size(value)
  }

  // higher-kinded parameter whose own parameter is covariant, in a covariant newtype
  @newtype final case class Litter[F[+_], +A](value: F[A])

  // contravariant + upper bound, with an instance method
  @newtype final case class Feeder[-A <: Animal](f: A => Int) {
    def feed(a: A): Int = f(a)
  }

  // lower bound
  @newtype final case class Shelter[A >: Cat](value: List[A])

  // derivingK: the instances are for `Repr`, the newtype's representation as a type constructor

  // one unbounded parameter
  trait Count[F[_]] {
    def count[A](fa: F[A]): Int
  }
  @newtype final case class Crate[A](value: List[A])
  implicit val countCrate: Count[Crate.Repr] = new Count[Crate.Repr] {
    def count[A](fa: Crate.Repr[A]): Int = fa.size
  }

  // one bounded, covariant parameter
  trait CountAnimals[F[_ <: Animal]] {
    def count[A <: Animal](fa: F[A]): Int
  }
  @newtype final case class Pen[+A <: Animal](value: List[A])
  implicit val countPen: CountAnimals[Pen.Repr] = new CountAnimals[Pen.Repr] {
    def count[A <: Animal](fa: Pen.Repr[A]): Int = fa.size
  }

  // two parameters, the first bounded
  trait Describe2[F[_ <: Animal, _]] {
    def describe: String
  }
  @newtype final case class Tagged[A <: Animal, B](value: (A, B))
  implicit val describeTagged: Describe2[Tagged.Repr] = new Describe2[Tagged.Repr] {
    def describe: String = "pair"
  }
}
