package io.estatico.newtype.macros

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/*
 * Regression: inside an instance method of a @newtype, a name that shadows the constructor parameter keeps its own
 * meaning.
 *
 * The plugin replaced every identifier with the constructor parameter's name by `$this$.asInstanceOf[Repr]`, by name
 * only. In
 *
 *     @newtype case class Herd(animals: Map[String, List[String]]) {
 *       def namesOf(kind: String) = animals.get(kind).toList.flatMap(animals => animals.map(_.toUpperCase))
 *     }
 *
 * the inner `animals.map` (the lambda parameter, a List[String]) became
 * `$this$.asInstanceOf[Map[String, List[String]]].map`: "value toUpperCase is not a member of (String, List[String])".
 * Where the types happen to agree the wrong value was used without an error.
 *
 * The cases below compile and behave the same with io.estatico newtype on Scala 2.13.
 */
class NewTypeShadowedParamTest extends AnyFlatSpec with Matchers {

  import NewTypeShadowedParamTest._

  private val herd = Herd(Map("cat" -> List("tom", "felix"), "dog" -> List("rex")))

  behavior of "@newtype instance method whose body binds the constructor parameter's name again"

  it should "use a lambda parameter of that name" in {
    herd.namesOf("cat") shouldBe List("TOM", "FELIX")
    herd.namesOf("cow") shouldBe Nil
  }

  it should "use a lambda parameter of that name inside a nested lambda" in {
    herd.initials shouldBe Set('t', 'f', 'r')
  }

  it should "use a lambda parameter of the same type as the constructor parameter" in {
    herd.keepKinds(Set("dog")).animals shouldBe Map("dog" -> List("rex"))
  }

  it should "use a pattern variable of that name" in {
    herd.sizes shouldBe Map("cat" -> 2, "dog" -> 1)
    herd.describe("dog") shouldBe "1 of dog"
    herd.describe("cow") shouldBe "none of 2 kinds"
  }

  it should "use a for-comprehension generator of that name" in {
    herd.shouted shouldBe List("TOM!", "FELIX!", "REX!")
  }

  it should "use a method parameter of that name" in {
    herd.replacedBy(Map("cow" -> List("daisy"))).kinds shouldBe Set("cow")
  }

  it should "use a local value of that name" in {
    herd.firstOr("nobody") shouldBe "nobody"
  }

  it should "still read the constructor parameter where nothing shadows it" in {
    herd.kinds shouldBe Set("cat", "dog")
    herd.animals("dog") shouldBe List("rex")
  }

  behavior of "@newtype with type parameters and such an instance method"

  it should "use the lambda parameter" in {
    Stack(List(List(1, 2), List(3))).flattened shouldBe List(1, 2, 3)
  }
}

object NewTypeShadowedParamTest {

  @newtype final case class Herd(animals: Map[String, List[String]]) {

    def kinds: Set[String] = animals.keySet

    // lambda parameter
    def namesOf(kind: String): List[String] =
      animals.get(kind).toList.flatMap(animals => animals.map(_.toUpperCase))

    // nested lambdas: the outer one binds the name, the inner one uses that binding
    def initials: Set[Char] =
      animals.values.flatMap(animals => animals.map(name => animals.find(_ == name).get.head)).toSet

    // lambda parameter of the constructor parameter's own type: with the name replaced this still compiles,
    // and returns the whole herd
    def keepKinds(kept: Set[String]): Herd =
      Herd(Option(animals.filter(e => kept(e._1))).map(animals => animals).get)

    // pattern variable in a case lambda
    def sizes: Map[String, Int] =
      animals.map { case (kind, animals) => kind -> animals.size }

    // pattern variable in a match; the scrutinee and the last case read the constructor parameter
    def describe(kind: String): String =
      animals.get(kind) match {
        case Some(animals) => s"${animals.size} of $kind"
        case None          => s"none of ${animals.size} kinds"
      }

    // for-comprehension generator
    def shouted: List[String] =
      for {
        animals <- animals.values.toList
        name <- animals
      } yield name.toUpperCase + "!"

    // method parameter
    def replacedBy(animals: Map[String, List[String]]): Herd = Herd(animals)

    // local value
    def firstOr(default: String): String = {
      val animals = List(default)
      animals.head
    }
  }

  @newtype final case class Stack[A](items: List[List[A]]) {
    def flattened: List[A] = items.flatMap(items => items)
  }
}
