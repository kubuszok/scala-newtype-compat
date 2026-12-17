package io.estatico.newtype.macros

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/*
 * Regression: the body of an instance method of a @newtype is used as written.
 *
 * The plugin printed each body with the compiler's tree printer and parsed the text again. The printer is not a
 * source printer: it puts the `{` of a `match` on its own line, indented less than the generated `def`, and the
 * Scala 3 parser stops the expression there ("'case' expected, but '{' found"); it breaks an interpolated string
 * over several lines ("unclosed string literal").
 *
 * The cases below compile and behave the same with io.estatico newtype on Scala 2.13.
 */
class NewTypeMethodBodyTest extends AnyFlatSpec with Matchers {

  import NewTypeMethodBodyTest._

  behavior of "@newtype instance method body"

  it should "allow a match as the whole body" in {
    Legs(2).kind shouldBe "bird"
    Legs(4).kind shouldBe "mammal"
    Legs(7).kind shouldBe "other"
  }

  it should "allow a match with guards, alternatives and binders" in {
    Legs(0).size shouldBe "none"
    Legs(2).size shouldBe "few"
    Legs(8).size shouldBe "8 (even)"
    Legs(9).size shouldBe "many"
  }

  it should "allow a match as a method-call receiver, as an argument and nested in a match" in {
    Legs(2).shout shouldBe "BIRD"
    Legs(4).padded shouldBe "<mammal>"
    Legs(4).versus(Legs(2)) shouldBe "more"
    Legs(2).versus(Legs(2)) shouldBe "same"
  }

  it should "allow a match on a tuple and on an Option" in {
    Legs(4).halves shouldBe Some(2)
    Legs(3).halves shouldBe None
    Legs(4).halfKind shouldBe "bird"
    Legs(3).halfKind shouldBe "odd"
  }

  it should "allow case lambdas and partial functions" in {
    Legs(3).upTo shouldBe List("1:odd", "2:even", "3:odd")
    Legs(5).evens shouldBe List(2, 4)
  }

  it should "allow interpolated strings" in {
    Legs(4).label shouldBe "4 legs (mammal)"
  }

  it should "allow try/catch, if/else, blocks and for comprehensions" in {
    Legs(4).dividedInto(8) shouldBe 2
    Legs(0).dividedInto(8) shouldBe -1
    Legs(3).pairs shouldBe List((1, 2), (1, 3), (2, 3))
    Legs(3).countdown shouldBe List(3, 2, 1)
  }
}

object NewTypeMethodBodyTest {

  @newtype final case class Legs(value: Int) {

    def kind: String = value match {
      case 2 => "bird"
      case 4 => "mammal"
      case _ => "other"
    }

    def size: String = value match {
      case 0               => "none"
      case 1 | 2 | 3       => "few"
      case n if n % 2 == 0 => s"$n (even)"
      case other @ (5 | 7) => other.toString
      case _               => "many"
    }

    def shout: String = (value match {
      case 2 => "bird"
      case _ => "other"
    }).toUpperCase

    def padded: String = List(
      "<",
      value match {
        case 4 => "mammal"
        case _ => "other"
      },
      ">"
    ).mkString

    def versus(other: Legs): String = value.compare(other.value) match {
      case 0 => "same"
      case n =>
        n match {
          case 1 => "more"
          case _ => "fewer"
        }
    }

    def halves: Option[Int] = (value / 2, value % 2) match {
      case (half, 0) => Some(half)
      case _         => None
    }

    def halfKind: String = halves match {
      case Some(half) => Legs(half).kind
      case None       => "odd"
    }

    def upTo: List[String] = (1 to value).toList.map {
      case n if n % 2 == 0 => s"$n:even"
      case n               => s"$n:odd"
    }

    def evens: List[Int] = (1 to value).toList.collect { case n if n % 2 == 0 => n }

    def label: String = s"$value legs ($kind)"

    def dividedInto(total: Int): Int =
      try total / value
      catch {
        case _: ArithmeticException => -1
      }

    def pairs: List[(Int, Int)] =
      for {
        a <- (1 to value).toList
        b <- (1 to value).toList
        if a < b
      } yield (a, b)

    def countdown: List[Int] = {
      var n = value
      val out = List.newBuilder[Int]
      while (n > 0) {
        out += n
        n -= 1
      }
      out.result()
    }
  }
}
