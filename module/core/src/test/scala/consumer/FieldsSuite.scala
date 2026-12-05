package consumer

import munit.FunSuite
import org.typelevel.log4cats.experimental.{Field, Fields}
import org.typelevel.log4cats.experimental.encoding.{Encoder, ValueEncoding}
import org.typelevel.log4cats.experimental.value.Value

final class FieldsSuite extends FunSuite {
  test("fromMap supports custom encoders and encodes only surviving values") {
    final case class Count(value: Int)
    var encoded = Vector.empty[Int]
    implicit val encoder: Encoder[Count] = new Encoder[Count] {
      def encode[V](value: Count)(out: ValueEncoding[V]): V = {
        encoded :+= value.value
        out.int64(value.value.toLong)
      }
    }
    val fields = Fields.fromMap(Map("keep" -> Count(1), "replace" -> Count(2)))
    assertEquals(encoded, Vector.empty[Int])
    val merged = fields ++ Fields(Field("replace", "winner"))
    assertEquals(
      merged.encode(ValueEncoding.value),
      Value.Obj(Map("keep" -> Value.Int64(1), "replace" -> Value.Text("winner")))
    )
    assertEquals(encoded, Vector(1))
  }

  test("fromMap validates keys before encoding") {
    intercept[IllegalArgumentException](Fields.fromMap(Map("" -> 1)))
    intercept[IllegalArgumentException](Fields.fromMap(Map((null: String) -> 1)))
  }

  test("fromMap reuses empty fields") {
    assert(Fields.fromMap(Map.empty[String, Int]) eq Fields.empty)
  }
}
